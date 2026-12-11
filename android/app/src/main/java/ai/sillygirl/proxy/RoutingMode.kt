package ai.sillygirl.proxy

enum class RoutingMode(val storageValue: String) {
    /** Internal CIDRs/domains -> OpenVPN, external -> Proxy (CN -> DIRECT if enabled). */
    PARALLEL("parallel"),

    /** OpenVPN tunnel dials through Proxy (`dialer-proxy: ACTIVE_PROXY`). */
    CHAIN_OVPN_OVER_PROXY("chain_ovpn_over_proxy"),

    /** Proxy tunnel dials through OpenVPN (`dialer-proxy: ACTIVE_OPENVPN`). */
    CHAIN_PROXY_OVER_OVPN("chain_proxy_over_ovpn");

    companion object {
        fun fromStorage(value: String?): RoutingMode =
            entries.firstOrNull { it.storageValue == value } ?: PARALLEL
    }
}
