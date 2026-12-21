package com.example.export

import com.example.engine.DomainStrategy
import com.example.engine.GeoIpDatabase
import com.example.engine.GeoSiteDatabase
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingRule
import org.json.JSONArray
import org.json.JSONObject

enum class ExportTab(val label: String, val fileName: String) {
    JSON("Routing JSON", "trusttunnel_routing.json"),
    TOML("TOML (legacy)", "trusttunnel_client.toml"),
    CPP("C++ Core", "routing_engine.hpp"),
    PIGEON("Pigeon API", "vpn_plugin_api.dart")
}

object TrustTunnelExporter {

    fun generateRoutingJson(
        rules: List<RoutingRule>,
        domainStrategy: DomainStrategy,
        defaultAction: RouteAction
    ): String {
        val root = JSONObject()
        root.put("version", 2)
        root.put("domainStrategy", domainStrategy.label)
        root.put("defaultAction", defaultAction.xrayOutbound)

        val assets = JSONObject()
        assets.put("geoipPath", "geo_assets/geoip.dat")
        assets.put("geositePath", "geo_assets/geosite.dat")
        root.put("geoAssets", assets)

        val rulesArr = JSONArray()
        rules.sortedBy { it.priority }.forEach { rule ->
            val obj = JSONObject()
            obj.put("name", rule.name)
            obj.put("enabled", rule.enabled)
            obj.put("action", rule.action.xrayOutbound)
            if (rule.protocol != RouteProtocol.ANY) {
                obj.put("protocol", rule.protocol.label.lowercase())
            }
            if (rule.ports.isNotBlank()) {
                obj.put("ports", rule.ports.trim())
            }
            val matchersArr = JSONArray()
            rule.matchers.forEach { matchersArr.put(it) }
            obj.put("matchers", matchersArr)
            rulesArr.put(obj)
        }
        root.put("rules", rulesArr)
        return root.toString(2)
    }

    /**
     * Generates a best-effort TOML fallback for current upstream TrustTunnelClient
     * by expanding non-blocking exclusions that match the opposite of defaultAction.
     */
    fun generateLegacyToml(
        rules: List<RoutingRule>,
        defaultAction: RouteAction,
        geoIpDb: GeoIpDatabase?,
        geoSiteDb: GeoSiteDatabase?
    ): String {
        val vpnMode = if (defaultAction == RouteAction.PROXY) "general" else "selective"
        val targetAction = if (defaultAction == RouteAction.PROXY) RouteAction.DIRECT else RouteAction.PROXY
        val expanded = linkedSetOf<String>()
        var skippedBlockRules = 0
        var skippedRegex = 0

        rules.filter { it.enabled }.sortedBy { it.priority }.forEach { rule ->
            if (rule.action == RouteAction.BLOCK) {
                skippedBlockRules++
                return@forEach
            }
            if (rule.action != targetAction) return@forEach

            for (raw in rule.matchers) {
                val lower = raw.lowercase()
                when {
                    lower.startsWith("geosite:") -> {
                        val tag = raw.substringAfter(":").substringBefore("@").lowercase()
                        val group = geoSiteDb?.groups?.get(tag)
                        if (group != null) {
                            group.domains.take(250).forEach { entry ->
                                when (entry.type.prefix) {
                                    "domain:" -> {
                                        expanded.add(entry.value)
                                        expanded.add("*.${entry.value}")
                                    }
                                    "full:" -> expanded.add(entry.value)
                                    else -> skippedRegex++
                                }
                            }
                        } else {
                            expanded.add("# TODO: load geosite.dat for $raw")
                        }
                    }
                    lower.startsWith("geoip:") -> {
                        val tag = raw.substringAfter(":").lowercase()
                        if (tag == "private") {
                            expanded.addAll(
                                listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8", "fc00::/7")
                            )
                        } else {
                            val group = geoIpDb?.groups?.get(tag)
                            if (group != null) {
                                group.cidrs.take(250).forEach { expanded.add(it.toCidrString()) }
                            } else {
                                expanded.add("# TODO: load geoip.dat for $raw")
                            }
                        }
                    }
                    lower.startsWith("domain:") -> {
                        val d = raw.substringAfter(":")
                        expanded.add(d)
                        expanded.add("*.$d")
                    }
                    lower.startsWith("full:") -> expanded.add(raw.substringAfter(":"))
                    lower.startsWith("keyword:") || lower.startsWith("regexp:") -> skippedRegex++
                    else -> expanded.add(raw)
                }
            }
        }

        return buildString {
            appendLine("# Fallback config for current TrustTunnelClient (unpatched core)")
            if (skippedBlockRules > 0) {
                appendLine("# WARNING: skipped $skippedBlockRules BLOCK rule(s) (not supported without Option 2)")
            }
            if (skippedRegex > 0) {
                appendLine("# WARNING: skipped $skippedRegex keyword/regexp entries")
            }
            appendLine("loglevel = \"info\"")
            appendLine("vpn_mode = \"$vpnMode\"")
            appendLine("exclusions_tcp_early_ack_enabled = true")
            appendLine("exclusions_preresolve_enabled = true")
            appendLine("exclusions_preresolve_max_queries = 50")
            appendLine("exclusions_scannable_ports = \"443,80,8080,8008,853\"")
            appendLine()
            appendLine("exclusions = [")
            expanded.forEach { item ->
                if (item.startsWith("#")) {
                    appendLine("    $item")
                } else {
                    appendLine("    \"$item\",")
                }
            }
            appendLine("]")
        }
    }

    fun generateCppBlueprint(): String = """
        // TrustTunnelClient: core/include/vpn/routing_engine.hpp
        // Full replacement of binary vpn_mode with an Xray/V2rayNG-style routing engine
        #pragma once
        #include <cstdint>
        #include <string>
        #include <string_view>
        #include <vector>

        namespace ag::vpn {

        enum class RouteAction : uint8_t {
            Proxy,
            Direct,
            Block
        };

        enum class DomainStrategy : uint8_t {
            AsIs,
            IpIfNonMatch,
            IpOnDemand
        };

        struct RouteRule {
            std::string name;
            std::vector<std::string> matchers; // geoip:ru, geosite:youtube, domain:, full:, keyword:, regexp:, CIDR
            RouteAction action = RouteAction::Proxy;
            uint8_t protocol = 0;              // 0=any, 6=tcp, 17=udp
            std::vector<std::pair<uint16_t, uint16_t>> port_ranges;
            bool enabled = true;
        };

        class IpRadixTree {
        public:
            void insert(const uint8_t* bytes, size_t len, uint8_t prefix, int rule_id);
            std::optional<int> match(const uint8_t* bytes, size_t len) const;
        private:
            struct Node { int32_t next[2]{-1, -1}; int32_t rule_id = -1; };
            std::vector<Node> nodes_{1};
        };

        class GeoDatLoader {
        public:
            bool load_geoip(std::string_view path);   // Protobuf GeoIPList -> CIDR vectors
            bool load_geosite(std::string_view path); // Protobuf GeoSiteList -> Domain entries
        };

        class RoutingEngine {
        public:
            bool configure(const std::vector<RouteRule>& rules,
                           const GeoDatLoader& geo,
                           DomainStrategy strategy,
                           RouteAction default_action);

            // Called for each connection instead of checking legacy vpn_mode
            RouteAction evaluate(std::string_view host,
                                 const uint8_t* ip,
                                 size_t ip_len,
                                 uint16_t port,
                                 uint8_t protocol) const;
        };

        } // namespace ag::vpn
    """.trimIndent()

    fun generatePigeonBlueprint(): String = """
        // TrustTunnelFlutterClient: plugins/vpn_plugin/pigeons/vpn_plugin_api.dart
        // Pigeon contract between Flutter UI and native TrustTunnelClient core
        import 'package:pigeon/pigeon.dart';

        enum PigeonRouteAction { proxy, direct, block }
        enum PigeonDomainStrategy { asIs, ipIfNonMatch, ipOnDemand }

        class PigeonRoutingRule {
          PigeonRoutingRule({
            required this.name,
            required this.matchers,
            required this.action,
            this.protocol = 'any',
            this.ports = '',
            this.enabled = true,
          });

          final String name;
          final List<String?> matchers;
          final PigeonRouteAction action;
          final String protocol;
          final String ports;
          final bool enabled;
        }

        class PigeonGeoAssetConfig {
          PigeonGeoAssetConfig({
            required this.geoipPath,
            required this.geositePath,
          });

          final String geoipPath;
          final String geositePath;
        }

        @HostApi()
        abstract class VpnRoutingHostApi {
          /// Loads binary geoip.dat / geosite.dat into C++ core without copying over Platform Channel
          bool reloadGeoAssets(PigeonGeoAssetConfig config);

          /// Atomically replaces ordered rules and rebuilds Radix/Domain Trie
          bool updateRoutingRules(
            List<PigeonRoutingRule> rules,
            PigeonDomainStrategy strategy,
            PigeonRouteAction defaultAction,
          );

          /// Tests a route on the real C++ engine and returns rule name + action
          String? testRoute(String target, int port, String protocol);
        }
    """.trimIndent()
}
