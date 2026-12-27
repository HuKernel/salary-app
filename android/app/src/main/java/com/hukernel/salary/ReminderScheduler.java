package com.hukernel.salary;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Calendar;

/**
 * 到点提醒（安装包）：每天记账提醒、发薪日提醒。到点由系统发一条通知，不用导入日历。
 * <p>
 * 每次只定"下一次"的闹钟，响了之后再定下一个：这样改过时间、跨月（2 月没有 30 号）、开机之后
 * 都能自己对上，不用在别的地方维护一套重复规则。设置存在 SharedPreferences 里，页面通过
 * {@link MainActivity} 的桥读写。
 */
final class ReminderScheduler {
    static final String KIND_DAILY = "daily";
    static final String KIND_PAYDAY = "payday";
    /** 闹钟到点时发给 {@link AlarmReceiver} 的动作 */
    static final String ACTION_FIRE = "com.hukernel.salary.action.REMINDER";
    private static final String EXTRA_KIND = "kind";
    private static final String EXTRA_AT = "at";
    /** 迟到多久就不提醒了：每天提醒过了一个钟头、发薪日提醒过了半天——再响只是打扰，已经不是用户等的那个点了 */
    private static final long LATE_DAILY_MS = 60 * 60_000L;
    private static final long LATE_PAYDAY_MS = 12 * 60 * 60_000L;
    private static final String PREFS = "reminders";
    private static final String CHANNEL_ID = "reminders";

    private ReminderScheduler() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 用户当前的某一个提醒：每天是 "时:分"，发薪日是 "日 时:分"，没开的是空串 */
    static String getSetting(Context context, String kind) {
        String value = prefs(context).getString(kind, "");
        return value == null ? "" : value;
    }

    static void setSetting(Context context, String kind, String value) {
        prefs(context).edit().putString(kind, value == null ? "" : value).apply();
    }

    /** 页面读的现状（JSON）：两个提醒各自的设置、能不能用精确闹钟、通知有没有被关 */
    static String stateJson(Context context) {
        try {
            return new JSONObject()
                    .put(KIND_DAILY, getSetting(context, KIND_DAILY))
                    .put(KIND_PAYDAY, getSetting(context, KIND_PAYDAY))
                    .put("exact", canScheduleExact(context))
                    .put("notifications", canNotify(context))
                    .toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** "时:分"（每天）或 "日 时:分"（发薪日） */
    static String formatSetting(int hour, int minute, int day) {
        String time = (hour < 10 ? "0" : "") + hour + ":" + (minute < 10 ? "0" : "") + minute;
        return day > 0 ? day + " " + time : time;
    }

    /** 从 now 起下一次响的时间；算不出来返回 -1 */
    static long nextTrigger(String kind, String setting, long now) {
        try {
            return computeNextTrigger(kind, setting, now);
        } catch (RuntimeException e) {
            return -1L;                     // 设置的写法不对（只可能在我们自己改了格式的时候发生）
        }
    }

    private static long computeNextTrigger(String kind, String setting, long now) {
        int day = 0;
        String time = setting;
        if (KIND_PAYDAY.equals(kind)) {
            int space = setting.indexOf(' ');
            if (space < 0) return -1L;
            day = Integer.parseInt(setting.substring(0, space));
            time = setting.substring(space + 1);
        }
        int colon = time.indexOf(':');
        if (colon < 0) return -1L;
        int hour = Integer.parseInt(time.substring(0, colon));
        int minute = Integer.parseInt(time.substring(colon + 1));

        Calendar base = Calendar.getInstance();
        base.setTimeInMillis(now);
        base.set(Calendar.SECOND, 0);
        base.set(Calendar.MILLISECOND, 0);
        if (day <= 0) {
            base.set(Calendar.HOUR_OF_DAY, hour);
            base.set(Calendar.MINUTE, minute);
            if (base.getTimeInMillis() <= now) base.add(Calendar.DAY_OF_MONTH, 1);
            return base.getTimeInMillis();
        }
        // 发薪日：从这个月开始，找下一个"这一天存在、而且还没到"的日期（2 月没有 30 号就跳到下个月）
        for (int offset = 0; offset < 24; offset++) {
            Calendar candidate = (Calendar) base.clone();
            candidate.set(Calendar.DAY_OF_MONTH, 1);
            candidate.add(Calendar.MONTH, offset);
            if (candidate.getActualMaximum(Calendar.DAY_OF_MONTH) < day) continue;
            candidate.set(Calendar.DAY_OF_MONTH, day);
            candidate.set(Calendar.HOUR_OF_DAY, hour);
            candidate.set(Calendar.MINUTE, minute);
            if (candidate.getTimeInMillis() > now) return candidate.getTimeInMillis();
        }
        return -1L;
    }

    /** 定在 at 这一刻响的闹钟。把 at 也带上：响的时候好知道是准时，还是被系统压后了很久才发出来的（见 fire） */
    private static PendingIntent alarmIntent(Context context, String kind, long at) {
        Intent intent = new Intent(context, AlarmReceiver.class)
                .setAction(ACTION_FIRE)
                .putExtra(EXTRA_KIND, kind)
                .putExtra(EXTRA_AT, at);
        return PendingIntent.getBroadcast(context, KIND_DAILY.equals(kind) ? 1 : 2, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 按当前的设置定"下一次"闹钟；设置是空的就取消 */
    static void schedule(Context context, String kind) {
        AlarmManager manager = (AlarmManager) context.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
        if (manager == null) return;
        String setting = getSetting(context, kind);
        long at = setting.isEmpty() ? -1L : nextTrigger(kind, setting, System.currentTimeMillis());
        if (at <= 0) {
            manager.cancel(alarmIntent(context, kind, 0L));
            return;
        }
        PendingIntent pending = alarmIntent(context, kind, at);
        ensureChannel(context);
        try {
            if (canScheduleExact(context)) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } else {
                // 系统没给"闹钟和提醒"的权限：普通闹钟只能定个"大概"的时间，厂商系统还会把它们攒着晚点一起发，
                // 通知可能晚几个小时才出来（定的时间都过了才响）。改用系统的闹钟（setAlarmClock）：
                // 它不需要这个权限，到点就响，省电模式也拦不住；代价是状态栏上会多一个闹钟图标
                manager.setAlarmClock(new AlarmManager.AlarmClockInfo(at, openIntent(context, kind)), pending);
            }
        } catch (Exception e) {
            try {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } catch (Exception ignored) {
                // 这个系统上连普通闹钟也定不了：下次打开应用会再试
            }
        }
    }

    static void cancel(Context context, String kind) {
        AlarmManager manager = (AlarmManager) context.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
        if (manager != null) manager.cancel(alarmIntent(context, kind, 0L));
    }

    /** 应用启动、开机、装完更新、权限变了之后：按设置把闹钟重新对一遍（已经对着的话就是重复定同一个，没有副作用） */
    static void ensure(Context context) {
        schedule(context, KIND_DAILY);
        schedule(context, KIND_PAYDAY);
    }

    private static boolean canScheduleExact(Context context) {
        AlarmManager manager = (AlarmManager) context.getApplicationContext().getSystemService(Context.ALARM_SERVICE);
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        try {
            return manager.canScheduleExactAlarms();
        } catch (Exception e) {
            return false;
        }
    }

    /** 通知发得出来吗：Android 13 起要有通知权限，另外用户可能把本应用的通知整个关了 */
    static boolean canNotify(Context context) {
        context = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled();
    }

    private static void ensureChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                context.getString(R.string.reminder_channel), NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription(context.getString(R.string.reminder_channel_desc));
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    /** 闹钟当初定在哪一刻响（没有这个信息时返回 0） */
    static long scheduledAt(Intent intent) {
        return intent == null ? 0L : intent.getLongExtra(EXTRA_AT, 0L);
    }

    /** 点开通知去哪儿：每日记账提醒直接进"记一笔"，发薪日提醒进应用 */
    private static PendingIntent openIntent(Context context, String kind) {
        boolean daily = KIND_DAILY.equals(kind);
        Intent open = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (daily) open.setAction(MainActivity.ACTION_ENTRY);
        return PendingIntent.getActivity(context, daily ? 11 : 12, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 闹钟响了：发一条通知，再定下一次。scheduledAt 是当初定的时刻 */
    static void fire(Context context, String kind, long scheduledAt) {
        context = context.getApplicationContext();
        boolean daily = KIND_DAILY.equals(kind);
        // 关机、深度省电的时候系统会把闹钟压后，隔很久才发出来：太晚了就不再提醒，只把下一次定上
        boolean late = scheduledAt > 0 && System.currentTimeMillis() - scheduledAt > (daily ? LATE_DAILY_MS : LATE_PAYDAY_MS);
        if (!late && canNotify(context)) {
            PendingIntent content = openIntent(context, kind);
            String text = context.getString(daily ? R.string.reminder_daily_text : R.string.reminder_payday_text);
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_reminder)
                    .setContentTitle(context.getString(daily ? R.string.reminder_daily_title : R.string.reminder_payday_title))
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(content)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER);
            try {
                NotificationManagerCompat.from(context).notify(daily ? 1001 : 1002, builder.build());
            } catch (Exception e) {
                // 通知权限在中途被收回：这条发不出去，不影响下一次
            }
        }
        schedule(context, kind);
    }
}
