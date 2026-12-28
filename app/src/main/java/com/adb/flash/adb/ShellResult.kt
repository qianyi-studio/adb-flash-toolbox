/*
 * ADB工具箱 - Shell 执行结果
 * 自研代码，以 GNU GPL-3.0 协议开源发布。
 */
package com.adb.flash.adb

/** shell 命令结果；老固件 v1 流不带退出码，exitCode 固定 0。 */
data class ShellResult(val output: String, val exitCode: Int)
