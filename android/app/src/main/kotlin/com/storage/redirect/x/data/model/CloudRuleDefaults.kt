package com.storage.redirect.x.data.model

// 每次只接受用户选中的一条建议，已有映射优先。
object CloudRuleDefaults {
    fun applyMapping(config: RedirectConfig, packageName: String, mapping: StoragePathMapping): RedirectConfig {
        val current = requireNotNull(config.getAppConfig(packageName))
        require(current.isEnabled && current.pathMappings.none { it.requestPath == mapping.requestPath })
        return config.addPathMapping(packageName, mapping)
    }
}
