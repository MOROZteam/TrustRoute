package com.example.data

import androidx.annotation.StringRes
import com.example.R
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingRule

data class PresetRuleTemplate(
    @StringRes val nameRes: Int,
    val matchers: List<String>,
    val action: RouteAction,
    val protocol: RouteProtocol = RouteProtocol.ANY,
    val ports: String = "",
    val enabled: Boolean = true,
    val priority: Int = 0
) {
    fun toRoutingRule(localizedName: String): RoutingRule = RoutingRule(
        name = localizedName,
        matchers = matchers,
        action = action,
        protocol = protocol,
        ports = ports,
        enabled = enabled,
        priority = priority
    )
}

data class RulePreset(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val defaultAction: RouteAction,
    val rules: List<PresetRuleTemplate>
)

object PresetRules {
    val ruDirectAndAdsBlock = RulePreset(
        id = "ru_direct_ads_block",
        titleRes = R.string.preset_ru_title,
        subtitleRes = R.string.preset_ru_subtitle,
        defaultAction = RouteAction.PROXY,
        rules = listOf(
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_ads,
                matchers = listOf("geosite:category-ads-all"),
                action = RouteAction.BLOCK,
                priority = 0
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_private,
                matchers = listOf("geoip:private", "domain:local", "full:localhost"),
                action = RouteAction.DIRECT,
                priority = 1
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_ru_domains,
                matchers = listOf("geosite:category-ru", "domain:ru", "domain:xn--p1ai"),
                action = RouteAction.DIRECT,
                priority = 2
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_ru_ips,
                matchers = listOf("geoip:ru"),
                action = RouteAction.DIRECT,
                priority = 3
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_block_quic,
                matchers = listOf("0.0.0.0/0", "::/0"),
                action = RouteAction.BLOCK,
                protocol = RouteProtocol.UDP,
                ports = "443",
                enabled = false,
                priority = 4
            )
        )
    )

    val selectiveProxy = RulePreset(
        id = "selective_proxy",
        titleRes = R.string.preset_selective_title,
        subtitleRes = R.string.preset_selective_subtitle,
        defaultAction = RouteAction.DIRECT,
        rules = listOf(
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_ads,
                matchers = listOf("geosite:category-ads-all"),
                action = RouteAction.BLOCK,
                priority = 0
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_google_ai,
                matchers = listOf("geosite:youtube", "geosite:google", "geosite:openai"),
                action = RouteAction.PROXY,
                priority = 1
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_telegram,
                matchers = listOf("geosite:telegram", "geoip:telegram"),
                action = RouteAction.PROXY,
                priority = 2
            )
        )
    )

    val globalSafe = RulePreset(
        id = "global_safe",
        titleRes = R.string.preset_global_title,
        subtitleRes = R.string.preset_global_subtitle,
        defaultAction = RouteAction.PROXY,
        rules = listOf(
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_private,
                matchers = listOf("geoip:private", "domain:local", "full:localhost"),
                action = RouteAction.DIRECT,
                priority = 0
            ),
            PresetRuleTemplate(
                nameRes = R.string.preset_rule_direct_dns,
                matchers = listOf("1.1.1.1", "8.8.8.8"),
                action = RouteAction.DIRECT,
                protocol = RouteProtocol.UDP,
                ports = "53",
                enabled = false,
                priority = 1
            )
        )
    )

    val all: List<RulePreset> = listOf(ruDirectAndAdsBlock, selectiveProxy, globalSafe)
}
