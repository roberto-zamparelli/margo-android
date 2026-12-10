// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.debug

import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import io.github.robertozamparelli.margo.BuildConfig

/** Logs every input event that reaches the app (debug builds only): `adb logcat -s MargoInput`. */
object InputLog {
    private const val TAG = "MargoInput"
    private var lastMoveLog = 0L

    private fun tool(t: Int) = when (t) {
        MotionEvent.TOOL_TYPE_FINGER -> "finger"
        MotionEvent.TOOL_TYPE_STYLUS -> "stylus"
        MotionEvent.TOOL_TYPE_ERASER -> "eraser"
        MotionEvent.TOOL_TYPE_MOUSE -> "mouse"
        else -> "tool$t"
    }

    private fun dev(id: Int) = InputDevice.getDevice(id)?.name ?: "dev$id"

    fun motion(where: String, e: MotionEvent) {
        if (!BuildConfig.DEBUG) return
        val a = e.actionMasked
        val isMove = a == MotionEvent.ACTION_MOVE || a == MotionEvent.ACTION_HOVER_MOVE
        if (isMove && e.eventTime - lastMoveLog < 150) return // moves: a few per second are enough
        if (isMove) lastMoveLog = e.eventTime
        val ptrs = (0 until e.pointerCount).joinToString(" ") { i ->
            "[id${e.getPointerId(i)} ${tool(e.getToolType(i))} x=%.0f y=%.0f p=%.2f size=%.2f tilt=%.2f]".format(
                e.getX(i), e.getY(i), e.getPressure(i), e.getSize(i), e.getAxisValue(MotionEvent.AXIS_TILT, i),
            )
        }
        Log.d(
            TAG,
            "$where ${MotionEvent.actionToString(e.action)} buttons=0x${Integer.toHexString(e.buttonState)}" +
                " flags=0x${Integer.toHexString(e.flags)} meta=0x${Integer.toHexString(e.metaState)}" +
                " src=0x${Integer.toHexString(e.source)} dev='${dev(e.deviceId)}' hist=${e.historySize} $ptrs",
        )
    }

    fun key(e: KeyEvent) {
        if (!BuildConfig.DEBUG) return
        Log.d(
            TAG,
            "key ${if (e.action == KeyEvent.ACTION_DOWN) "DOWN" else if (e.action == KeyEvent.ACTION_UP) "UP" else e.action}" +
                " ${KeyEvent.keyCodeToString(e.keyCode)} scan=${e.scanCode} repeat=${e.repeatCount}" +
                " meta=0x${Integer.toHexString(e.metaState)} src=0x${Integer.toHexString(e.source)} dev='${dev(e.deviceId)}'",
        )
    }
}
