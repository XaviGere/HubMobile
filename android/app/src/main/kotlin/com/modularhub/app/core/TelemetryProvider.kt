package com.modularhub.app.core

interface TelemetryProvider {
    fun batteryPercent(): Int?
    fun temperatureC(): Double?
    fun powerRatio(): Double?
}
