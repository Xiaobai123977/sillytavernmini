package com.stmini.core.engine.facade

import com.stmini.core.model.ConnectionProfile

/**
 * 轻量宿主挂载点：协调者在容器初始化时放入共享 ConnectionProfileService；
 * 未挂载时返回 null，调用方（STscript /profile 系列或设置页）自行使用进程内默认实例。
 * currentSetupProvider 可选地提供「当前 AI 连接快照」采集回调，供 /profile-create /profile-update 使用。
 */
object ConnectionProfileHost {
    @Volatile
    var service: ConnectionProfileService? = null

    @Volatile
    var currentSetupProvider: (suspend () -> ConnectionProfile)? = null

    fun resolveOptional(): ConnectionProfileService? = service

    fun resolve(): ConnectionProfileService {
        service?.let { return it }
        synchronized(this) {
            if (service == null) {
                service = ConnectionProfileService()
            }
            return service!!
        }
    }
}