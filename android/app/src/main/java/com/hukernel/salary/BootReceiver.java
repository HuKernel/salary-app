package com.hukernel.salary;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机、装完更新、"闹钟和提醒"权限变了之后，把提醒的闹钟重新对一遍。
 * 开机后之前定的闹钟全没了；装完更新应用会被系统停掉再启动，也一样。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)) {
            ReminderScheduler.ensure(context);
        }
    }
}
