# AGP keeps the application, activity, VPN/tile services, and receivers from the merged manifest.
# libv2ray.aar keeps the Go/JNI bindings, Room keeps its generated database constructor, and
# CameraX keeps the metadata-loaded Camera2Config provider, quirks, and framework callbacks.
# Coroutines and OkHttp supply rules for their service-loading and optional platform dependencies.
#
# Room entities/DAOs, ZXing readers, and the tunnel, routing, diagnostics, and log code are
# referenced directly. Let R8 optimize them and report unresolved dependencies.
