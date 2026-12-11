package moe.shizuku.manager.rish;

import android.content.ClipData;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Pure-Java ART / Binder bridge invoked by Shizuku+ Terminal scripts via:
 *   CLASSPATH=$(pm path moe.shizuku.privileged.api | head -n 1 | cut -d: -f2) \
 *   app_process /system/bin moe.shizuku.manager.rish.ShellBridgeHelper <cmd> [args...]
 * Runs at shell ceiling privileges (uid 2000, u:r:shell:s0 or uid 0 root) with full Android JVM + Binder access.
 */
public final class ShellBridgeHelper {

    public static void main(String[] args) {
        if (args == null || args.length == 0) {
            printUsage();
            System.exit(1);
            return;
        }
        String cmd = args[0];
        String[] subArgs = new String[Math.max(0, args.length - 1)];
        System.arraycopy(args, 1, subArgs, 0, subArgs.length);

        try {
            switch (cmd) {
                case "http":
                    runHttp(subArgs);
                    break;
                case "sql":
                    runSql(subArgs);
                    break;
                case "svc":
                    runSvc(subArgs);
                    break;
                case "abx":
                    runAbx(subArgs);
                    break;
                case "dex":
                    runDex(subArgs);
                    break;
                case "clip-get":
                    runClipGet();
                    break;
                case "clip-set":
                    runClipSet(subArgs);
                    break;
                default:
                    System.err.println("Unknown helper command: " + cmd);
                    printUsage();
                    System.exit(2);
            }
        } catch (Throwable t) {
            System.err.println("[shz-bridge error] " + t.getClass().getSimpleName() + ": " + t.getMessage());
            System.exit(1);
        }
    }

    private static void printUsage() {
        System.out.println("Shizuku+ app_process Binder Bridge");
        System.out.println("Commands: http | sql | svc | abx | dex | clip-get | clip-set");
    }

    // 1. Full Java HTTPS/HTTP REST client (zero external curl/openssl binary needed)
    private static void runHttp(String[] args) throws Exception {
        String method = "GET";
        String urlStr = null;
        String body = null;
        boolean showHeaders = false;
        Map<String, String> headers = new LinkedHashMap<>();

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("-i".equals(a) || "-v".equals(a) || "--include".equals(a)) {
                showHeaders = true;
            } else if ("-X".equals(a) && i + 1 < args.length) {
                method = args[++i].toUpperCase(Locale.US);
            } else if ("-H".equals(a) && i + 1 < args.length) {
                String h = args[++i];
                int idx = h.indexOf(':');
                if (idx > 0) {
                    headers.put(h.substring(0, idx).trim(), h.substring(idx + 1).trim());
                }
            } else if ("-d".equals(a) && i + 1 < args.length) {
                body = args[++i];
                if ("GET".equals(method)) method = "POST";
            } else if (!a.startsWith("-")) {
                if (urlStr == null && (a.startsWith("http://") || a.startsWith("https://"))) {
                    urlStr = a;
                } else if (urlStr == null && !a.contains(".")) {
                    method = a.toUpperCase(Locale.US);
                } else if (urlStr == null) {
                    urlStr = "https://" + a;
                }
            }
        }

        if (urlStr == null) {
            System.err.println("Usage: shz-http [-i] [-X METHOD] [-H 'Key: Val'] [-d 'body'] <url>");
            System.exit(1);
            return;
        }

        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "ShizukuPlus-Shell/1.0 (Android " + Build.VERSION.RELEASE + ")");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }

        if (body != null) {
            conn.setDoOutput(true);
            if (!headers.containsKey("Content-Type")) {
                conn.setRequestProperty("Content-Type",
                        body.trim().startsWith("{") || body.trim().startsWith("[")
                                ? "application/json; charset=utf-8"
                                : "application/x-www-form-urlencoded");
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }

        int code = conn.getResponseCode();
        String msg = conn.getResponseMessage();
        if (showHeaders) {
            System.out.println("HTTP " + code + " " + (msg == null ? "" : msg));
            for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
                if (e.getKey() != null) {
                    System.out.println(e.getKey() + ": " + String.join(", ", e.getValue()));
                }
            }
            System.out.println();
        }

        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) != -1) {
                System.out.write(buf, 0, r);
            }
            System.out.flush();
            is.close();
        }
        conn.disconnect();
        if (code >= 400) System.exit(22);
    }

    // 2. Native Android SQLiteDatabase CLI (works even without /system/bin/sqlite3)
    private static void runSql(String[] args) {
        if (args.length == 0) {
            System.err.println("Usage: shz-sql [--rw] <db_path> [.tables | .schema [table] | \"SQL QUERY\"]");
            System.exit(1);
            return;
        }
        boolean rw = false;
        List<String> positional = new ArrayList<>();
        for (String a : args) {
            if ("--rw".equals(a)) rw = true;
            else positional.add(a);
        }
        if (positional.isEmpty()) {
            System.err.println("Missing database path");
            System.exit(1);
            return;
        }
        String dbPath = positional.get(0);
        String query = positional.size() > 1 ? positional.get(1) : ".tables";

        File f = new File(dbPath);
        if (!f.exists()) {
            System.err.println("Database file not found: " + dbPath);
            System.exit(1);
            return;
        }

        int flags = rw ? SQLiteDatabase.OPEN_READWRITE : SQLiteDatabase.OPEN_READONLY;
        SQLiteDatabase db = SQLiteDatabase.openDatabase(dbPath, null, flags);
        try {
            if (".tables".equalsIgnoreCase(query)) {
                try (Cursor c = db.rawQuery(
                        "SELECT name, type FROM sqlite_master WHERE type IN ('table','view') ORDER BY name", null)) {
                    while (c.moveToNext()) {
                        String t = c.getString(0);
                        String type = c.getString(1);
                        long count = -1;
                        try (Cursor cnt = db.rawQuery("SELECT COUNT(*) FROM \"" + t.replace("\"", "\"\"") + "\"", null)) {
                            if (cnt.moveToFirst()) count = cnt.getLong(0);
                        } catch (Throwable ignored) {}
                        System.out.println(type + "\t" + t + (count >= 0 ? " (" + count + " rows)" : ""));
                    }
                }
            } else if (query.toLowerCase(Locale.US).startsWith(".schema")) {
                String target = query.length() > 7 ? query.substring(7).trim() : null;
                String sql = (target != null && !target.isEmpty())
                        ? "SELECT sql FROM sqlite_master WHERE name = ? AND sql IS NOT NULL"
                        : "SELECT sql FROM sqlite_master WHERE sql IS NOT NULL ORDER BY name";
                try (Cursor c = db.rawQuery(sql, (target != null && !target.isEmpty()) ? new String[]{target} : null)) {
                    while (c.moveToNext()) {
                        System.out.println(c.getString(0) + ";");
                    }
                }
            } else {
                String upper = query.trim().toUpperCase(Locale.US);
                if (upper.startsWith("SELECT") || upper.startsWith("PRAGMA") || upper.startsWith("WITH") || upper.startsWith("EXPLAIN")) {
                    try (Cursor c = db.rawQuery(query, null)) {
                        String[] cols = c.getColumnNames();
                        System.out.println(String.join(" | ", cols));
                        System.out.println("-".repeat(Math.min(80, Math.max(12, cols.length * 14))));
                        int rows = 0;
                        while (c.moveToNext()) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < cols.length; i++) {
                                if (i > 0) sb.append(" | ");
                                int t = c.getType(i);
                                if (t == Cursor.FIELD_TYPE_NULL) sb.append("NULL");
                                else if (t == Cursor.FIELD_TYPE_BLOB) sb.append("<blob:" + c.getBlob(i).length + "B>");
                                else sb.append(c.getString(i));
                            }
                            System.out.println(sb.toString());
                            rows++;
                        }
                        System.out.println("(" + rows + " rows)");
                    }
                } else {
                    if (!rw) {
                        System.err.println("Write query requires --rw flag");
                        System.exit(1);
                        return;
                    }
                    db.execSQL(query);
                    System.out.println("Query executed successfully.");
                }
            }
        } finally {
            db.close();
        }
    }

    // 3. Direct ServiceManager Binder inspector
    private static void runSvc(String[] args) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        if (args.length == 0 || "--list".equals(args[0])) {
            Method listMethod = sm.getMethod("listServices");
            Method checkMethod = sm.getMethod("checkService", String.class);
            String[] services = (String[]) listMethod.invoke(null);
            if (services == null) return;
            String filter = (args.length >= 2) ? args[1].toLowerCase(Locale.US) : null;
            int shown = 0;
            for (String s : services) {
                if (filter != null && !s.toLowerCase(Locale.US).contains(filter)) continue;
                String desc = "?";
                boolean alive = false;
                try {
                    IBinder b = (IBinder) checkMethod.invoke(null, s);
                    if (b != null) {
                        alive = b.pingBinder();
                        desc = b.getInterfaceDescriptor();
                    }
                } catch (Throwable ignored) {}
                System.out.println(s + "\t[" + (alive ? "ALIVE" : "DEAD") + "]\t" + desc);
                shown++;
            }
            System.out.println("Total shown: " + shown + " / " + services.length + " Binder services");
            return;
        }

        String name = args[0];
        Method getMethod = sm.getMethod("getService", String.class);
        IBinder binder = (IBinder) getMethod.invoke(null, name);
        if (binder == null) {
            System.err.println("Binder service not found: " + name);
            System.exit(1);
            return;
        }
        System.out.println("Service   : " + name);
        System.out.println("Alive     : " + binder.pingBinder());
        System.out.println("Interface : " + binder.getInterfaceDescriptor());
        if (args.length > 1 && "dump".equals(args[1])) {
            String[] dumpArgs = new String[Math.max(0, args.length - 2)];
            System.arraycopy(args, 2, dumpArgs, 0, dumpArgs.length);
            ParcelFileDescriptor stdout = ParcelFileDescriptor.fromFd(1);
            binder.dump(stdout.getFileDescriptor(), dumpArgs);
        }
    }

    // 4. Android Binary XML (ABX) decoder using ART's built-in Xml.resolvePullParser
    private static void runAbx(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: shz-abx <file.xml>");
            System.exit(1);
            return;
        }
        File f = new File(args[0]);
        if (!f.exists()) {
            System.err.println("File not found: " + args[0]);
            System.exit(1);
            return;
        }
        try (InputStream is = new BufferedInputStream(new FileInputStream(f))) {
            XmlPullParser parser;
            if (Build.VERSION.SDK_INT >= 31) {
                Method m = Xml.class.getMethod("resolvePullParser", InputStream.class);
                parser = (XmlPullParser) m.invoke(null, is);
            } else {
                parser = Xml.newPullParser();
                parser.setInput(is, "UTF-8");
            }
            int event = parser.getEventType();
            int depth = 0;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    StringBuilder sb = new StringBuilder();
                    sb.append("  ".repeat(depth)).append("<").append(parser.getName());
                    int attrs = parser.getAttributeCount();
                    for (int i = 0; i < attrs; i++) {
                        sb.append(" ").append(parser.getAttributeName(i))
                                .append("=\"").append(parser.getAttributeValue(i)).append("\"");
                    }
                    sb.append(">");
                    System.out.println(sb);
                    depth++;
                } else if (event == XmlPullParser.TEXT) {
                    String txt = parser.getText();
                    if (txt != null && !txt.trim().isEmpty()) {
                        System.out.println("  ".repeat(depth) + txt.trim());
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    depth = Math.max(0, depth - 1);
                    System.out.println("  ".repeat(depth) + "</" + parser.getName() + ">");
                }
                event = parser.next();
            }
        }
    }

    // 5. Pure-Java APK & DEX Inspector (zero native aapt/dexdump binaries required)
    private static void runDex(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: shz-dex <apk_path_or_package> [class_filter]");
            System.exit(1);
            return;
        }
        String target = args[0];
        String filter = args.length > 1 ? args[1].toLowerCase(Locale.US) : null;
        File apkFile = new File(target);
        if (!apkFile.exists()) {
            // Resolve via `pm path <pkg>`
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", "pm path '" + target.replace("'", "") + "' | head -n 1 | cut -d: -f2"});
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String resolved = br.readLine();
            p.waitFor();
            if (resolved == null || resolved.trim().isEmpty()) {
                System.err.println("APK or package not found: " + target);
                System.exit(1);
                return;
            }
            apkFile = new File(resolved.trim());
        }

        System.out.println("APK: " + apkFile.getAbsolutePath() + " (" + (apkFile.length() / 1024) + " KB)");
        try (ZipFile zip = new ZipFile(apkFile)) {
            List<String> libs = new ArrayList<>();
            List<ZipEntry> dexEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            int totalEntries = 0;
            while (entries.hasMoreElements()) {
                ZipEntry ze = entries.nextElement();
                totalEntries++;
                String n = ze.getName();
                if (n.startsWith("lib/") && n.endsWith(".so")) libs.add(n);
                else if (n.startsWith("classes") && n.endsWith(".dex")) dexEntries.add(ze);
            }
            System.out.println("Entries: " + totalEntries + " | DEX files: " + dexEntries.size() + " | Native libs: " + libs.size());
            if (!libs.isEmpty()) {
                System.out.println("Native ABIs/libs (first 12):");
                for (int i = 0; i < Math.min(12, libs.size()); i++) {
                    System.out.println("  " + libs.get(i));
                }
            }

            int totalClasses = 0;
            int printed = 0;
            for (ZipEntry de : dexEntries) {
                byte[] dexBytes = readAll(zip.getInputStream(de));
                List<String> classes = parseDexClassNames(dexBytes);
                totalClasses += classes.size();
                for (String cls : classes) {
                    if (filter == null || cls.toLowerCase(Locale.US).contains(filter)) {
                        if (printed < 120) {
                            System.out.println("  " + cls);
                            printed++;
                        }
                    }
                }
            }
            System.out.println("Total DEX classes: " + totalClasses + (printed >= 120 ? " (showing first 120 matches; pass a filter to narrow)" : ""));
        }
    }

    private static List<String> parseDexClassNames(byte[] dex) {
        List<String> out = new ArrayList<>();
        if (dex.length < 112) return out;
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x') return out;
        ByteBuffer buf = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
        int stringIdsSize = buf.getInt(56);
        int stringIdsOff = buf.getInt(60);
        int typeIdsSize = buf.getInt(64);
        int typeIdsOff = buf.getInt(68);
        int classDefsSize = buf.getInt(96);
        int classDefsOff = buf.getInt(100);

        for (int i = 0; i < classDefsSize; i++) {
            int defPos = classDefsOff + i * 32;
            if (defPos + 4 > dex.length) break;
            int typeIdx = buf.getInt(defPos);
            if (typeIdx < 0 || typeIdx >= typeIdsSize) continue;
            int strIdx = buf.getInt(typeIdsOff + typeIdx * 4);
            if (strIdx < 0 || strIdx >= stringIdsSize) continue;
            int strDataOff = buf.getInt(stringIdsOff + strIdx * 4);
            if (strDataOff <= 0 || strDataOff >= dex.length) continue;
            String raw = readMutf8(dex, strDataOff);
            if (raw.startsWith("L") && raw.endsWith(";")) {
                out.add(raw.substring(1, raw.length() - 1).replace('/', '.'));
            } else {
                out.add(raw);
            }
        }
        return out;
    }

    private static String readMutf8(byte[] data, int offset) {
        int pos = offset;
        // Skip ULEB128 utf16 size
        while (pos < data.length && (data[pos] & 0x80) != 0) pos++;
        pos++;
        int start = pos;
        while (pos < data.length && data[pos] != 0) pos++;
        return new String(data, start, Math.max(0, pos - start), StandardCharsets.UTF_8);
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int r;
        while ((r = is.read(buf)) != -1) out.write(buf, 0, r);
        is.close();
        return out.toByteArray();
    }

    // 6. Direct IClipboard Binder access fallback for devices without `cmd clipboard`
    private static void runClipGet() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "clipboard");
        if (b == null) throw new IllegalStateException("clipboard binder null");
        Class<?> stub = Class.forName("android.content.IClipboard$Stub");
        Object svc = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
        ClipData clip = null;
        for (Method m : svc.getClass().getMethods()) {
            if ("getPrimaryClip".equals(m.getName())) {
                Class<?>[] pt = m.getParameterTypes();
                try {
                    if (pt.length == 2 && pt[0] == String.class && pt[1] == int.class) {
                        clip = (ClipData) m.invoke(svc, "com.android.shell", 0);
                        break;
                    } else if (pt.length == 3 && pt[0] == String.class && pt[1] == String.class && pt[2] == int.class) {
                        clip = (ClipData) m.invoke(svc, "com.android.shell", null, 0);
                        break;
                    } else if (pt.length == 4) {
                        clip = (ClipData) m.invoke(svc, "com.android.shell", null, 0, 0);
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (clip != null && clip.getItemCount() > 0) {
            CharSequence txt = clip.getItemAt(0).getText();
            if (txt != null) System.out.println(txt.toString());
        }
    }

    private static void runClipSet(String[] args) throws Exception {
        String text;
        if (args.length > 0) {
            text = String.join(" ", args);
        } else {
            byte[] all = readAll(System.in);
            text = new String(all, StandardCharsets.UTF_8);
        }
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "clipboard");
        if (b == null) throw new IllegalStateException("clipboard binder null");
        Class<?> stub = Class.forName("android.content.IClipboard$Stub");
        Object svc = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
        ClipData clip = ClipData.newPlainText("Shizuku+", text);
        boolean invoked = false;
        for (Method m : svc.getClass().getMethods()) {
            if ("setPrimaryClip".equals(m.getName())) {
                Class<?>[] pt = m.getParameterTypes();
                try {
                    if (pt.length == 3 && pt[0] == ClipData.class) {
                        m.invoke(svc, clip, "com.android.shell", 0);
                        invoked = true;
                        break;
                    } else if (pt.length == 4 && pt[0] == ClipData.class) {
                        m.invoke(svc, clip, "com.android.shell", null, 0);
                        invoked = true;
                        break;
                    } else if (pt.length == 5 && pt[0] == ClipData.class) {
                        m.invoke(svc, clip, "com.android.shell", null, 0, 0);
                        invoked = true;
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (!invoked) throw new UnsupportedOperationException("No compatible setPrimaryClip binder signature");
        System.out.println("Clipboard updated (" + text.length() + " chars)");
    }
}
