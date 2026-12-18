package moe.shizuku.manager.management

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import moe.shizuku.manager.Manifest
import moe.shizuku.manager.authorization.AuthorizationManager
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.lifecycle.Resource

class AppsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = getApplication<Application>().applicationContext

    private val _packages = MutableLiveData<Resource<List<PackageInfo>>>()
    val packages = _packages as LiveData<Resource<List<PackageInfo>>>

    private val _grantedCount = MutableLiveData<Resource<Int>>()
    val grantedCount = _grantedCount as LiveData<Resource<Int>>

    fun load(onlyCount: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val list: MutableList<PackageInfo> = ArrayList()
                var count = 0
                val serviceRunning = ShizukuStateMachine.isRunning()
                if (serviceRunning) {
                    for (pi in AuthorizationManager.getPackages(
                        exclude = listOf(appContext.packageName)
                    )) {
                        val ai = pi.applicationInfo ?: continue
                        list.add(pi)
                        if (AuthorizationManager.granted(pi.packageName, ai.uid)) count++
                    }
                } else {
                    list.addAll(scanCompatiblePackagesLocally())
                }
                val pm = appContext.packageManager
                list.sortBy { pi ->
                    pi.applicationInfo?.loadLabel(pm)?.toString()?.lowercase() ?: pi.packageName
                }
                if (!onlyCount) _packages.postValue(Resource.success(list))
                _grantedCount.postValue(Resource.success(count))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Fall back to local PackageManager scan so the Home App Manager card still lists compatible apps
                val fallback = runCatching { scanCompatiblePackagesLocally() }.getOrDefault(emptyList())
                if (!onlyCount) _packages.postValue(Resource.success(fallback))
                _grantedCount.postValue(Resource.success(0))
            }
        }
    }

    private fun scanCompatiblePackagesLocally(): List<PackageInfo> {
        val pm = appContext.packageManager
        val flags = PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS
        val installed = runCatching { pm.getInstalledPackages(flags) }.getOrDefault(emptyList())
        val selfPkg = appContext.packageName
        val compatible = ArrayList<PackageInfo>()
        for (pi in installed) {
            if (pi.packageName == selfPkg) continue
            val hasMeta = pi.applicationInfo?.metaData?.getBoolean("moe.shizuku.client.V3_SUPPORT") == true
            val hasPerm = pi.requestedPermissions?.contains(Manifest.permission.API_V23) == true
            if (hasMeta || hasPerm) {
                compatible.add(pi)
            }
        }
        return compatible
    }
}
