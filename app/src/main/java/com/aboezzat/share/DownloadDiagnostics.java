package com.aboezzat.share;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.CheckBox;
import android.view.View;
import android.graphics.Typeface;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class DownloadDiagnostics {
    private static final String PREFS = "AboEzzatSharePrefs";
    private static final String LATEST = "latest_download_diagnostic";
    private static final String HISTORY = "download_diagnostic_history";
    private DownloadDiagnostics() {}

    static void record(Context context, JSONObject item, String phase, String reason) {
        if (context == null) return;
        try {
            JSONObject report = new JSONObject();
            report.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date()));
            report.put("app", "AboAdam Cast");
            report.put("version", version(context));
            report.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            report.put("android", Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
            report.put("phase", phase == null ? "تنزيل الوسائط" : phase);
            report.put("reason", reason == null ? "سبب غير محدد" : reason);
            report.put("title", item == null ? "" : item.optString("title", ""));
            report.put("type", item == null ? "" : item.optString("type", ""));
            report.put("operation", item == null ? "" : item.optString("operation", "direct-download"));
            report.put("source_url", item == null ? "" : item.optString("source_url", item.optString("url", "")));
            report.put("media_url", item == null ? "" : item.optString("url", ""));
            report.put("referer", item == null ? "" : item.optString("referer", ""));
            report.put("file", item == null ? "" : item.optString("file", ""));
            report.put("received_bytes", item == null ? 0 : item.optLong("bytes", 0));
            report.put("total_bytes", item == null ? -1 : item.optLong("total", -1));
            report.put("network", network(context));
            report.put("diagnosis", diagnose(reason));
            String text = format(report);
            android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.edit().putString(LATEST, text).apply();
            JSONArray old;
            try { old = new JSONArray(prefs.getString(HISTORY, "[]")); } catch (Exception e) { old = new JSONArray(); }
            JSONArray next = new JSONArray();
            next.put(text);
            for (int i = 0; i < old.length() && i < 49; i++) next.put(old.optString(i));
            prefs.edit().putString(HISTORY, next.toString()).apply();
        } catch (Exception ignored) {}
    }


    // One shared entry point for failures from every app subsystem, not only downloads.
    static void recordFailure(Context context, String phase, Throwable error, String details) {
        StringBuilder reason = new StringBuilder();
        if (details != null && !details.trim().isEmpty()) reason.append(details.trim());
        if (error != null) {
            if (reason.length() > 0) reason.append("\n");
            reason.append(error.getClass().getName()).append(": ")
                    .append(error.getMessage() == null ? "(no message)" : error.getMessage());
            java.io.StringWriter trace = new java.io.StringWriter();
            error.printStackTrace(new java.io.PrintWriter(trace));
            reason.append("\nStack trace:\n").append(trace.toString());
        }
        record(context, null, phase == null ? "خطأ عام داخل التطبيق" : phase,
                reason.length() == 0 ? "فشل غير محدد" : reason.toString());
    }

    static void recordFailure(Context context, String phase, String details) {
        recordFailure(context, phase, null, details);
    }

    static void recordFailure(Context context, String phase, Throwable error) {
        recordFailure(context, phase, error, "");
    }

    static void recordExtraction(Context context, String pageUrl, String reason) {
        JSONObject item = new JSONObject();
        try { item.put("source_url", pageUrl); item.put("url", ""); item.put("type", "video"); item.put("operation", "page-extraction"); }
        catch (Exception ignored) {}
        record(context, item, "استخراج رابط الفيديو من الصفحة", reason);
    }

    static void showLatest(Activity activity) {
        showHistory(activity);
    }

    /** Manage saved diagnostics: inspect, delete one, delete selected, or clear all. */
    static void showHistory(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        android.content.SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSONArray history;
        try { history = new JSONArray(prefs.getString(HISTORY, "[]")); }
        catch (Exception e) { history = new JSONArray(); }
        if (history.length() == 0) {
            String latest = prefs.getString(LATEST, "");
            if (!latest.isEmpty()) history.put(latest);
        }
        if (history.length() == 0) {
            new AlertDialog.Builder(activity).setTitle("تقارير التشخيص")
                    .setMessage("لا توجد تقارير محفوظة حاليًا.")
                    .setPositiveButton("حسنًا", null).show();
            return;
        }

        final ArrayList<String> reports = new ArrayList<>();
        for (int i = 0; i < history.length(); i++) {
            String value = history.optString(i, "");
            if (!value.isEmpty()) reports.add(value);
        }
        final Set<Integer> selected = new HashSet<>();
        final boolean[] syncingSelection = {false};
        final AlertDialog[] historyDialog = new AlertDialog[1];
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        CheckBox selectAll = new CheckBox(activity);
        selectAll.setText("تحديد كل التقارير");
        selectAll.setTextColor(0xFFFFFFFF);
        panel.addView(selectAll);
        ScrollView scroll = new ScrollView(activity);
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        for (int i = 0; i < reports.size(); i++) {
            final int index = i;
            String report = reports.get(i);
            String time = "تقرير فشل";
            for (String line : report.split("\\n")) {
                if (line.startsWith("time:")) { time = line.substring(5).trim(); break; }
            }
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, pad / 3, 0, pad / 3);
            CheckBox check = new CheckBox(activity);
            check.setText(time);
            check.setTextColor(0xFFFFFFFF);
            check.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            check.setOnCheckedChangeListener((button, checked) -> {
                if (checked) selected.add(index); else selected.remove(index);
                syncingSelection[0] = true;
                selectAll.setChecked(selected.size() == reports.size());
                syncingSelection[0] = false;
            });
            TextView view = new TextView(activity);
            view.setText("عرض");
            view.setTextColor(0xFF80CBC4);
            view.setTypeface(null, Typeface.BOLD);
            view.setPadding(pad / 2, pad / 2, pad / 2, pad / 2);
            view.setOnClickListener(v -> new AlertDialog.Builder(activity)
                    .setTitle("تفاصيل تقرير التشخيص").setMessage(report)
                    .setPositiveButton("نسخ", (d, w) -> copy(activity, report))
                    .setNeutralButton("مشاركة", (d, w) -> share(activity, report))
                    .setNegativeButton("إغلاق", null).show());
            TextView delete = new TextView(activity);
            delete.setText("حذف");
            delete.setTextColor(0xFFFF8A80);
            delete.setTypeface(null, Typeface.BOLD);
            delete.setPadding(pad / 2, pad / 2, pad / 2, pad / 2);
            delete.setOnClickListener(v -> new AlertDialog.Builder(activity)
                    .setTitle("حذف التقرير؟").setMessage("سيتم حذف هذا التقرير نهائيًا من سجل التشخيص.")
                    .setPositiveButton("حذف", (d, w) -> {
                        ArrayList<String> remaining = new ArrayList<>(reports);
                        remaining.remove(index);
                        saveReports(prefs, remaining);
                        Toast.makeText(activity, "تم حذف التقرير", Toast.LENGTH_SHORT).show();
                        if (historyDialog[0] != null) historyDialog[0].dismiss();
                        showHistory(activity);
                    }).setNegativeButton("إلغاء", null).show());
            row.addView(check);
            row.addView(view);
            row.addView(delete);
            rows.addView(row);
            View divider = new View(activity);
            divider.setBackgroundColor(0x33444444);
            rows.addView(divider, new LinearLayout.LayoutParams(-1, Math.max(1, pad / 24)));
        }
        selectAll.setOnCheckedChangeListener((button, checked) -> {
            if (syncingSelection[0]) return;
            selected.clear();
            if (checked) for (int i = 0; i < reports.size(); i++) selected.add(i);
            for (int i = 0; i < rows.getChildCount(); i++) {
                View child = rows.getChildAt(i);
                if (child instanceof LinearLayout) {
                    LinearLayout row = (LinearLayout) child;
                    if (row.getChildCount() > 0 && row.getChildAt(0) instanceof CheckBox) {
                        CheckBox box = (CheckBox) row.getChildAt(0);
                        box.setOnCheckedChangeListener(null);
                        box.setChecked(checked);
                        final int index = i / 2;
                        box.setOnCheckedChangeListener((b, value) -> {
                            if (value) selected.add(index); else selected.remove(index);
                            syncingSelection[0] = true;
                            selectAll.setChecked(selected.size() == reports.size());
                            syncingSelection[0] = false;
                        });
                    }
                }
            }
        });
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, (int) (Math.min(reports.size(), 7) * 66 * activity.getResources().getDisplayMetrics().density)));
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("تقارير التشخيص (" + reports.size() + ")")
                .setView(panel)
                .setPositiveButton("حذف المحدد", (d, w) -> {
                    if (selected.isEmpty()) {
                        Toast.makeText(activity, "حدد تقريرًا واحدًا على الأقل", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ArrayList<String> remaining = new ArrayList<>();
                    for (int i = 0; i < reports.size(); i++) if (!selected.contains(i)) remaining.add(reports.get(i));
                    saveReports(prefs, remaining);
                    Toast.makeText(activity, "تم حذف " + selected.size() + " تقرير", Toast.LENGTH_SHORT).show();
                    if (historyDialog[0] != null) historyDialog[0].dismiss();
                    showHistory(activity);
                })
                .setNeutralButton("حذف الكل", (d, w) -> new AlertDialog.Builder(activity)
                        .setTitle("حذف كل التقارير؟")
                        .setMessage("سيتم حذف جميع تقارير التشخيص المحفوظة.")
                        .setPositiveButton("حذف الكل", (confirm, which) -> {
                            saveReports(prefs, new ArrayList<>());
                            Toast.makeText(activity, "تم حذف جميع التقارير", Toast.LENGTH_SHORT).show();
                        }).setNegativeButton("إلغاء", null).show())
                .setNegativeButton("إغلاق", null).create();
        historyDialog[0] = dialog;
        dialog.show();
    }

    private static void saveReports(android.content.SharedPreferences prefs, ArrayList<String> reports) {
        JSONArray array = new JSONArray();
        for (String report : reports) array.put(report);
        android.content.SharedPreferences.Editor edit = prefs.edit().putString(HISTORY, array.toString());
        if (reports.isEmpty()) edit.remove(LATEST);
        else edit.putString(LATEST, reports.get(0));
        edit.apply();
    }

    static void showExtractionFailure(Activity activity, String url, String reason) {
        recordExtraction(activity, url, reason);
        String report = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LATEST, "");
        new AlertDialog.Builder(activity).setTitle("تعذر استخراج الفيديو")
                .setMessage((reason == null ? "فشل استخراج رابط الوسائط." : reason)
                        + "\nتم حفظ تقرير تشخيص كامل.")
                .setPositiveButton("نسخ التقرير", (d, w) -> copy(activity, report))
                .setNeutralButton("مشاركة التقرير", (d, w) -> share(activity, report))
                .setNegativeButton("إغلاق", null).show();
    }

    private static void copy(Context context, String report) {
        ClipboardManager manager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) manager.setPrimaryClip(ClipData.newPlainText("AboAdam Cast diagnostic", report));
        Toast.makeText(context, "تم نسخ تقرير التشخيص", Toast.LENGTH_SHORT).show();
    }

    private static void share(Context context, String report) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, "AboAdam Cast • Download diagnostic");
        intent.putExtra(Intent.EXTRA_TEXT, report);
        context.startActivity(Intent.createChooser(intent, "مشاركة تقرير التشخيص"));
    }

    private static String version(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName + " (" + (Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode) + ")";
        } catch (Exception e) { return "unknown"; }
    }

    private static String network(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities caps = active == null || cm == null ? null : cm.getNetworkCapabilities(active);
            if (caps == null) return "غير متصل أو غير معروف";
            StringBuilder value = new StringBuilder();
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) value.append("Wi-Fi ");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) value.append("Mobile ");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) value.append("Ethernet ");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) value.append("VPN ");
            value.append("internet=").append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
            return value.toString();
        } catch (Exception e) { return "غير متاح: " + e.getClass().getSimpleName(); }
    }

    private static String diagnose(String reason) {
        String value = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
        if (value.contains("login_required") || value.contains("sign in to confirm")
                || value.contains("not a bot") || value.contains("confirm you're not a bot")) {
            return "YouTube رفض استخراج الفيديو كمستخدم مجهول (LOGIN_REQUIRED) ولم يُرجع رابط وسائط. افتح YouTube داخل متصفح AboAdam Cast وسجّل الدخول إلى حسابك بنفسك إذا كان لديك حساب، ثم أعد المحاولة بعد اكتمال تحميل الصفحة. إذا استمر الرفض، جرّب إيقاف VPN أو تغيير خادم VPN/الشبكة وانتظر قليلًا؛ قد يكون عنوان IP مقيّدًا مؤقتًا. لا يمكن للتطبيق تجاوز اختبار التحقق الذي يفرضه YouTube.";
        }
        if (value.contains("http 401") || value.contains("http 403")) return "رفض المصدر الطلب؛ قد يكون الرابط منتهي الصلاحية أو يحتاج جلسة/صلاحية مشاهدة.";
        if (value.contains("http 404")) return "المصدر لم يجد الملف؛ أعد استخراج رابط جديد من صفحة الفيديو.";
        if (value.contains("http 429")) return "المصدر فرض حدًا مؤقتًا للطلبات؛ انتظر ثم أعد المحاولة.";
        if (value.contains("timeout")) return "انتهت مهلة الاتصال؛ افحص الشبكة أو جرّب رابطًا جديدًا.";
        if (value.contains("ssl") || value.contains("certificate")) return "فشل اتصال TLS/الشهادة؛ تحقق من وقت الجهاز والشبكة.";
        if (value.contains("ffmpeg") || value.contains("mux") || value.contains("دمج")) return "فشل فك/دمج مسارات الوسائط؛ راجع تفاصيل FFmpeg والرابط المتكيف.";
        if (value.contains("فارغ") || value.contains("صفر بايت")) return "استجابة المصدر فارغة أو ليست ملف وسائط مباشرًا.";
        return "السبب يحتاج مراجعة تفاصيل الخطأ ومرحلة التنفيذ؛ التقرير يحتوي بيانات المحاولة لتحديد الإصلاح.";
    }

    private static String format(JSONObject r) {
        String[] keys = {"time","app","version","device","android","phase","reason","diagnosis","title","type","operation","source_url","media_url","referer","file","received_bytes","total_bytes","network"};
        StringBuilder out = new StringBuilder("AboAdam Cast • Download Diagnostic\n");
        for (String key : keys) out.append(key).append(": ").append(r.optString(key, "")).append('\n');
        return out.toString();
    }
}
