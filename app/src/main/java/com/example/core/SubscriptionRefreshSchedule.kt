package com.example.core

enum class SubscriptionRefreshSchedule(val hours: Int) {
    MANUAL(0),
    HOURLY(1),
    EVERY_6_HOURS(6),
    EVERY_12_HOURS(12),
    DAILY(24);

    companion object {
        val DEFAULT = EVERY_12_HOURS
    }
}
