// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Stefan Gangefors

package se.gangefors.moto

import android.content.Context
import androidx.core.content.edit

/**
 * Where the first steps have got to, in their own app-private preferences
 * file (never in Android's backup, see the data extraction rules). Stored
 * values are read back as untrusted: a value of the wrong type reads as
 * missing.
 */
object FirstRunPrefs {
    private const val FILE = "first_run"
    private const val STEP = "step"
    private const val LOCATION_ASKED = "location_asked"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The stored step (or done); null when none, or not one we wrote. */
    fun stored(context: Context): FirstRunStored? =
        firstRunStateOf(runCatching { prefs(context).getString(STEP, null) }.getOrNull())

    fun store(context: Context, value: FirstRunStored) {
        prefs(context).edit { putString(STEP, value.key) }
    }

    /** Whether the first steps launched Android's location prompt before. */
    fun locationAsked(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(LOCATION_ASKED, false) }.getOrDefault(false)

    fun markLocationAsked(context: Context) {
        prefs(context).edit { putBoolean(LOCATION_ASKED, true) }
    }
}
