package com.hukernel.salary;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 到点的闹钟：发通知，并定下一下次（见 {@link ReminderScheduler}） */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!ReminderScheduler.ACTION_FIRE.equals(intent.getAction())) return;
        String kind = intent.getStringExtra("kind");
        if (kind != null) ReminderScheduler.fire(context, kind, ReminderScheduler.scheduledAt(intent));
    }
}
