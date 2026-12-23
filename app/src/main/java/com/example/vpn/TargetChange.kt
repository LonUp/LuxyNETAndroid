package com.example.vpn

import com.example.core.AutomaticServerSelector.SelectionPlan

internal sealed interface TargetChange {
    data object Applied : TargetChange
    data object ConfirmReconnect : TargetChange
    data object Superseded : TargetChange
    data class Unavailable(val plan: SelectionPlan) : TargetChange
}
