package com.ramrom.emumanager.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/** The beta feedback thread. Opening it is the user's choice; the app never sends anything itself. */
const val FEEDBACK_URL = "https://github.com/ramizarif/ramrom-emu-manager/discussions/1"

fun openFeedback(context: Context) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(FEEDBACK_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try { context.startActivity(intent) } catch (_: ActivityNotFoundException) { }
}
