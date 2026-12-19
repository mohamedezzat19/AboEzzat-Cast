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
            for (int i = 0; i < old.length() && i < 9; i++) next.put(old.optString(i));
            prefs.edit().putString(HISTORY, next.toString()).apply();
        } catch (Exception ignored) {}
    }


    // One shared entry point for failures from every app subsystem, not only downloads.
    static void recordFailure(Context context, String phase, Throwable error, String details) {
        StringBuilder reason = new StringBuilder();
        if (details != null && !details.trim().isEmpty()) reason.append(details.trim());
        if (error != null) {
            if (reason.length() > 0) reason.append("\\n");
            reason.append(error.getClass().getName()).append(": ")
                    .append(error.getMessage() == null ? "(no message)" : error.getMessage());
            java.io.StringWriter trace = new java.io.StringWriter();
            error.printStackTrace(new java.io.PrintWriter(trace));
            reason.append("\\nStack trace:\\n").append(trace.toString());
        }
        record(context, null, phase == null ? "خطأ عام داخل التطبيق" : phase,
                reason.length() == 0 ? "فشل غير محدد" : reason.toString());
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
        if (activity == null || activity.isFinishing()) return;
        String report = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(LATEST, "");
        if (report.isEmpty()) {
            new AlertDialog.Builder(activity).setTitle("تشخيص آخر خطأ")
                    .setMessage("لا يوجد تقرير فشل محفوظ حتى الآن. عند حدوث خطأ في الاستخراج أو التنزيل أو الدمج سيُحفظ التقرير هنا تلقائيًا.")
                    .setPositiveButton("حسنًا", null).show();
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("آخر تقرير فشل شامل")
                .setMessage("آخر فشل محفوظ من التطبيق بالكامل، بما في ذلك الأعطال غير المتوقعة والأخطاء المسجلة من الوحدات المختلفة، مع المرحلة والتفاصيل والجهاز والشبكة.")
                .setPositiveButton("نسخ التقرير", (d, w) -> copy(activity, report))
                .setNeutralButton("مشاركة التقرير", (d, w) -> share(activity, report))
                .setNegativeButton("إغلاق", null).show();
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
