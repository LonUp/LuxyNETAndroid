package com.example

import com.example.core.ClientPolicy
import com.example.core.EffectiveTrafficPolicy
import com.example.data.local.ServerProfileEntity
import com.example.data.model.StabilitySettings
import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.VerificationTransport
import com.example.xraycore.XrayConfigCompiler
import okhttp3.OkHttpClient
import java.net.Proxy

internal val configTestEndpoint = VerificationEndpoint(23019, "fixture-user", "fixture-password")

internal fun compileTestTunnelConfig(
    node: ServerProfileEntity?,
    settings: StabilitySettings = StabilitySettings(),
    endpoint: VerificationEndpoint = configTestEndpoint,
    deviceCountry: String? = null
) = XrayConfigCompiler.compileXrayConfigObject(
    node, EffectiveTrafficPolicy.resolve(settings, deviceCountry), endpoint, ClientPolicy.settings(settings).mtu
)

internal fun directVerificationTransport(): VerificationTransport =
    VerificationTransport(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build())
