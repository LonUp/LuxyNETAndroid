package com.example

import com.example.xraycore.VerificationEndpoint
import com.example.xraycore.VerificationTransport
import okhttp3.OkHttpClient
import java.net.Proxy

internal val configTestEndpoint = VerificationEndpoint(23019, "fixture-user", "fixture-password")

internal fun directVerificationTransport(): VerificationTransport =
    VerificationTransport(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build())
