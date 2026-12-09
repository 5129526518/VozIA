package com.tuyo.traductor

import android.content.Context

/** Ajustes que el usuario cambia desde la pantalla principal. */
object Config {
    private fun p(ctx: Context) = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    /** Volumen (en %) al que queda el audio original mientras el doblaje está activo. */
    fun duck(ctx: Context): Int = p(ctx).getInt("duck", 20)

    fun setDuck(ctx: Context, v: Int) {
        p(ctx).edit().putInt("duck", v).apply()
    }

    /** 0 = rápido, 1 = equilibrado, 2 = preciso. */
    fun latency(ctx: Context): Int = p(ctx).getInt("latency", 1).coerceIn(0, 2)

    fun setLatency(ctx: Context, v: Int) {
        p(ctx).edit().putInt("latency", v).apply()
    }
}
