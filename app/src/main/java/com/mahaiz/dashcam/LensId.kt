package com.mahaiz.dashcam

enum class LensId(val id: String, val label: String) {
    MAIN("main", "后置主摄"),
    ULTRA_WIDE("ultra_wide", "后置超广角"),
    TELE("tele", "后置长焦"),
    FRONT("front", "前置（可选）");
}

