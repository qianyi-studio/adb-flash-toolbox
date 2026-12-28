/*
 * ADB工具箱 - AdbLib Base64 适配
 * 自研适配层，以 GNU GPL-3.0 协议开源发布；底层协议来自
 * cgutman/AdbLib（BSD-3-Clause）。
 */
package com.adb.flash.adb

import android.util.Base64
import com.cgutman.adblib.AdbBase64

/** 用 Android 系统 Base64 实现 AdbLib 要求的编码接口，不换行。 */
class AndroidBase64 : AdbBase64 {
    override fun encodeToString(data: ByteArray): String =
        Base64.encodeToString(data, Base64.NO_WRAP)
}
