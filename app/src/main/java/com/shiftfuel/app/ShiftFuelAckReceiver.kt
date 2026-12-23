package com.shiftfuel.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ShiftIron confirms a meal broadcast. The ack is explicit to this app:
 * action {@code com.vesperasoftworks.ACTION_SHIFT_FUEL_ACK}, extras
 * {@code date} and {@code received_at_epoch}.
 */
class ShiftFuelAckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != null && action != ShiftIronSyncBroadcaster.ACK_ACTION) return
        val date = intent.getStringExtra("date") ?: return
        if (!intent.hasExtra("received_at_epoch")) return
        val receivedAt = intent.getLongExtra("received_at_epoch", 0L)
        ShiftIronSyncBroadcaster.noteAck(context, date, receivedAt)
    }
}
