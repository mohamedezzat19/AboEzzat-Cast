package com.aboezzat.share;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import androidx.core.content.FileProvider;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import android.webkit.WebSettings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.ReturnCode;

final class BrowserFileDownloader {
    private static final String PREFS = "AboEzzatSharePrefs";
    private static final String KEY = "in_app_download_items";
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(2, TimeUnit.HOURS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    private BrowserFileDownloader() {}

    static void start(Activity activity, String url, String type, String hintedMime, String referer) {
        start(activity, url, type, hintedMime, referer, null, null);
    }

    static void start(Activity activity, String url, String type, String hintedMime, String referer, String contentTitle, String posterUrl) {
        requestNotificationPermission(activity);
        if (activity == null || url == null || url.trim().isEmpty()) {
            if (activity != null) Toast.makeText(activity, "رابط التنزيل غير صالح", Toast.LENGTH_LONG).show();
            return;
        }
        final String target = url.trim();
        if (!(target.startsWith("http://") || target.startsWith("https://"))) {
            Toast.makeText(activity, "المتصفح لا يستطيع تنزيل هذا النوع من الروابط مباشرة", Toast.LENGTH_LONG).show();
            return;
        }
        String lower = target.toLowerCase(Locale.ROOT);
        if (lower.contains(".m3u8") || lower.contains(".mpd") || lower.contains(".flv") || lower.contains("pull-")) {
            Toast.makeText(activity, "هذا بث مباشر/متكيف؛ يحتاج تنزيل المقاطع ودمجها، وليس ملفاً عادياً", Toast.LENGTH_LONG).show();
            return;
        }

        String extension = extensionFromUrl(target);
        String mime;
        if ("audio".equals(type) && (extension.isEmpty() || ".mp4".equals(extension))) {
            mime = hintedMime != null && hintedMime.toLowerCase(Locale.ROOT).startsWith("audio/")
                    ? normalizeMime(hintedMime, "", type) : "audio/mp4";
            extension = extensionForMime(mime, type);
            if (extension.isEmpty() || ".mp4".equals(extension)) extension = ".m4a";
        } else {
            mime = normalizeMime(hintedMime, extension, type);
            if (extension.isEmpty()) extension = extensionForMime(mime, type);
        }
        long id = System.currentTimeMillis();
        String fallbackTitle = "image".equals(type) ? "صورة" : "audio".equals(type) ? "ملف صوتي" : "فيديو";
        String title = contentTitle == null || contentTitle.trim().isEmpty() ? fallbackTitle : contentTitle.trim();
        String fileName = safeFileBase(title) + "_" + id + extension;
        JSONObject item = new JSONObject();
        try {
            item.put("id", id);
            item.put("title", title);
            item.put("file", fileName);
            item.put("type", type);
            item.put("mime", mime);
            item.put("url", target);
            item.put("source_url", referer == null || referer.isEmpty() ? target : referer);
            item.put("referer", referer == null ? "" : referer);
            if (posterUrl != null && (posterUrl.startsWith("http://") || posterUrl.startsWith("https://"))) item.put("poster", posterUrl);
            item.put("status", "downloading");
            item.put("bytes", 0L);
            item.put("total", -1L);
            item.put("progress", -1);
            item.put("created", System.currentTimeMillis());
            saveItem(activity, item);
            postDownloadNotification(activity, item);
        } catch (Exception ignored) {}

        Toast.makeText(activity, "بدأ تنزيل الملف داخل متصفح AboEzzat", Toast.LENGTH_SHORT).show();
        final String finalName = fileName;
        final String finalMime = mime;
        final long recordId = id;
        final String finalType = type;
        final String finalReferer = referer == null ? "" : referer;
        final String cookie = CookieManager.getInstance().getCookie(target);
        final String userAgent = WebSettings.getDefaultUserAgent(activity);
        final Context app = activity.getApplicationContext();

        AsyncTask.execute(() -> {
            Uri destination = null;
            boolean published = false;
            long received = 0L;
            try {
                Request.Builder requestBuilder = new Request.Builder()
                        .url(target)
                        .get()
                        .header("User-Agent", userAgent)
                        .header("Accept", "*/*")
                        .header("Accept-Encoding", "identity");
                if (cookie != null && !cookie.isEmpty()) requestBuilder.header("Cookie", cookie);
                if (!finalReferer.isEmpty() && (finalReferer.startsWith("http://") || finalReferer.startsWith("https://"))) {
                    requestBuilder.header("Referer", finalReferer);
                }

                try (Response response = CLIENT.newCall(requestBuilder.build()).execute()) {
                    if (!response.isSuccessful()) throw new java.io.IOException("HTTP " + response.code());
                    ResponseBody body = response.body();
                    if (body == null) throw new java.io.IOException("السيرفر أرسل استجابة فارغة");
                    String responseMime = body.contentType() == null ? "" : body.contentType().toString().toLowerCase(Locale.ROOT);
                    if (responseMime.startsWith("text/html") || responseMime.startsWith("application/json")
                            || responseMime.startsWith("text/plain") && body.contentLength() < 1024) {
                        throw new java.io.IOException("الموقع أرسل صفحة ويب بدلاً من ملف الوسائط؛ قد يحتاج تسجيل دخول أو رابطاً صالحاً");
                    }
                    long total = body.contentLength();
                    // Switch from "connecting" to a real byte-based progress value
                    // as soon as the response headers arrive.
                    updateProgress(app, recordId, 0L, total);
                    destination = createDestination(app, finalName, finalMime);
                    if (destination == null) throw new java.io.IOException("تعذر إنشاء ملف في مجلد التنزيلات");

                    try (InputStream input = body.byteStream();
                         OutputStream output = app.getContentResolver().openOutputStream(destination, "w")) {
                        if (output == null) throw new java.io.IOException("تعذر فتح ملف التنزيل للكتابة");
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        long lastUpdate = 0L;
                        while ((count = input.read(buffer)) != -1) {
                            output.write(buffer, 0, count);
                            received += count;
                            long now = System.currentTimeMillis();
                            if (now - lastUpdate >= 500) {
                                updateProgress(app, recordId, received, total);
                                lastUpdate = now;
                            }
                        }
                        output.flush();
                    }

                    if (received <= 0) throw new java.io.IOException("الملف المستلم حجمه صفر بايت");
                    if (total > 0 && received != total) {
                        throw new java.io.IOException("التنزيل غير مكتمل: وصل " + received + " من " + total + " بايت");
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues ready = new ContentValues();
                        ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        app.getContentResolver().update(destination, ready, null, null);
                    }
                    published = true;
                    updateComplete(app, recordId, destination, received);
                    Uri finalUri = destination;
                    long finalBytes = received;
                    if (activity != null) activity.runOnUiThread(() ->
                            Toast.makeText(activity, "اكتمل التنزيل ✓ (" + formatBytes(finalBytes) + ")", Toast.LENGTH_LONG).show());
                }
            } catch (Exception error) {
                if (destination != null && !published) {
                    try { app.getContentResolver().delete(destination, null, null); } catch (Exception ignored) {}
                }
                updateFailed(app, recordId, error.getMessage() == null ? "فشل التنزيل" : error.getMessage());
                String message = error.getMessage() == null ? "فشل التنزيل" : error.getMessage();
                if (activity != null) activity.runOnUiThread(() ->
                        Toast.makeText(activity, "لم يكتمل التنزيل: " + message, Toast.LENGTH_LONG).show());
            }
        });
    }


    /** Extracts audio from either a muxed video file or a standalone audio rendition and saves MP3. */
    static void startMp3(Activity activity, String sourceUrl, String referer, String title) {
        requestNotificationPermission(activity);
        if (activity == null || !isHttpUrl(sourceUrl)) {
            if (activity != null) Toast.makeText(activity, "رابط مصدر الصوت غير صالح", Toast.LENGTH_LONG).show();
            return;
        }
        final String source = sourceUrl.trim();
        // Adaptive HLS/DASH sources must be read by FFmpeg itself; downloading
        // the playlist as a regular file would only save a tiny manifest.
        final boolean adaptiveSource = isAdaptiveOrLive(source);
        final Context app = activity.getApplicationContext();
        final long id = System.currentTimeMillis();
        final String safeTitle = title == null || title.trim().isEmpty() ? "صوت" : title.trim();
        final String fileName = safeFileBase(safeTitle) + "_" + id + ".mp3";
        JSONObject record = new JSONObject();
        try {
            record.put("id", id); record.put("title", safeTitle); record.put("file", fileName);
            record.put("type", "audio"); record.put("mime", "audio/mpeg");
            record.put("url", source); record.put("source_url", referer == null ? source : referer); record.put("referer", referer == null ? "" : referer); record.put("status", "downloading");
            record.put("bytes", 0L); record.put("total", -1L); record.put("progress", -1);
            record.put("created", System.currentTimeMillis()); record.put("operation", "mp3");
            saveItem(activity, record);
            postDownloadNotification(activity, record);
        } catch (Exception ignored) {}
        Toast.makeText(activity, "بدأ استخراج الصوت وتحويله إلى MP3", Toast.LENGTH_SHORT).show();
        final String pageReferer = referer == null ? "" : referer;
        final String userAgent = WebSettings.getDefaultUserAgent(activity);
        AsyncTask.execute(() -> {
            File input = null, output = null;
            Uri destination = null;
            boolean published = false;
            try {
                File work = new File(app.getCacheDir(), "media_downloads");
                if (!work.exists() && !work.mkdirs()) throw new java.io.IOException("تعذر إنشاء مجلد العمل");
                input = File.createTempFile("mp3_source_", ".media", work);
                output = File.createTempFile("mp3_output_", ".mp3", work);
                long bytes = 0L;
                String inputArgument;
                String inputHeaders = "";
                if (adaptiveSource) {
                    updateProgressStage(app, id, 0L, "قراءة بث HLS/DASH واستخراج الصوت");
                    String cookie = CookieManager.getInstance().getCookie(source);
                    StringBuilder headers = new StringBuilder();
                    if (isHttpUrl(pageReferer)) headers.append("Referer: ").append(pageReferer).append("\\r\\n");
                    if (cookie != null && !cookie.isEmpty()) headers.append("Cookie: ").append(cookie).append("\\r\\n");
                    if (headers.length() > 0) inputHeaders = " -headers " + ffmpegQuote(headers.toString());
                    inputArgument = ffmpegQuote(source);
                } else {
                    bytes = downloadToTemp(source, input, pageReferer, userAgent, app, id, 0L, "تنزيل مصدر الصوت");
                    inputArgument = ffmpegQuote(input.getAbsolutePath());
                }
                updateProgressStage(app, id, bytes, "تحويل الصوت إلى MP3");
                String command = "-y -user_agent " + ffmpegQuote(userAgent) + inputHeaders
                        + " -i " + inputArgument
                        + " -map 0:a:0 -vn -c:a libmp3lame -q:a 2 "
                        + ffmpegQuote(output.getAbsolutePath());
                com.arthenica.ffmpegkit.FFmpegSession session = FFmpegKit.execute(command);
                if (!ReturnCode.isSuccess(session.getReturnCode()) || !output.isFile() || output.length() <= 0) {
                    String details = session.getFailStackTrace();
                    throw new java.io.IOException("تعذر استخراج المسار الصوتي: "
                            + (details == null || details.trim().isEmpty()
                            ? String.valueOf(session.getReturnCode()) : details));
                }
                long outputBytes = output.length();
                destination = createDestination(app, fileName, "audio/mpeg");
                if (destination == null) throw new java.io.IOException("تعذر إنشاء ملف MP3 في التنزيلات");
                try (InputStream in = new FileInputStream(output); OutputStream out = openDestination(app, destination)) {
                    if (out == null) throw new java.io.IOException("تعذر فتح ملف MP3 النهائي");
                    byte[] buffer = new byte[64 * 1024]; int count;
                    while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                    out.flush();
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues ready = new ContentValues();
                    ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    app.getContentResolver().update(destination, ready, null, null);
                }
                published = true;
                updateComplete(app, id, destination, outputBytes);
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        "اكتمل استخراج الصوت وحفظ MP3 ✓ (" + formatBytes(outputBytes) + ")",
                        Toast.LENGTH_LONG).show());
            } catch (Exception error) {
                if (destination != null && !published) {
                    try { app.getContentResolver().delete(destination, null, null); } catch (Exception ignored) {}
                }
                String message = error.getMessage() == null ? "فشل تحويل الصوت إلى MP3" : error.getMessage();
                updateFailed(app, id, message);
                activity.runOnUiThread(() -> Toast.makeText(activity, "تعذر إنشاء MP3: " + message, Toast.LENGTH_LONG).show());
            } finally {
                if (input != null) input.delete();
                if (output != null) output.delete();
            }
        });
    }

    /**
     * Downloads the selected video and separate audio rendition, then muxes them
     * into one MP4 without re-encoding. Unsupported codecs/containers fail clearly.
     */
    static void startMux(Activity activity, String videoUrl, String audioUrl, String referer, String title) {
        startMux(activity, videoUrl, audioUrl, referer, title, null);
    }

    static void startMux(Activity activity, String videoUrl, String audioUrl, String referer, String title, String posterUrl) {
        requestNotificationPermission(activity);
        if (activity == null || videoUrl == null || videoUrl.trim().isEmpty()
                || audioUrl == null || audioUrl.trim().isEmpty()) {
            if (activity != null) Toast.makeText(activity, "حدد مسار فيديو ومسار صوت أولاً", Toast.LENGTH_LONG).show();
            return;
        }
        final String video = videoUrl.trim();
        final String audio = audioUrl.trim();
        if (!isHttpUrl(video) || !isHttpUrl(audio)) {
            Toast.makeText(activity, "رابط الفيديو أو الصوت غير صالح", Toast.LENGTH_LONG).show();
            return;
        }
        if (isAdaptiveOrLive(video) || isAdaptiveOrLive(audio)) {
            Toast.makeText(activity, "المسارات المباشرة أو المتكيفة تحتاج معالجة مقاطع خاصة؛ لم يبدأ تنزيل ملف ناقص", Toast.LENGTH_LONG).show();
            return;
        }

        final long recordId = System.currentTimeMillis();
        final String safeTitle = title == null || title.trim().isEmpty() ? "فيديو بصوت وصورة" : title.trim();
        final String fileName = safeFileBase(safeTitle) + "_" + recordId + "_merged.mp4";
        JSONObject record = new JSONObject();
        try {
            record.put("id", recordId);
            record.put("title", safeTitle);
            record.put("file", fileName);
            record.put("type", "video");
            record.put("mime", "video/mp4");
            record.put("url", video);
            record.put("audio_url", audio);
            record.put("status", "downloading");
            record.put("bytes", 0L);
            record.put("total", -1L);
            record.put("progress", 0);
            record.put("created", System.currentTimeMillis());
            record.put("operation", "mux");
            if (posterUrl != null && (posterUrl.startsWith("http://") || posterUrl.startsWith("https://"))) record.put("poster", posterUrl);
            saveItem(activity, record);
            postDownloadNotification(activity, record);
        } catch (Exception ignored) {}

        Toast.makeText(activity, "بدأ تنزيل مسار الفيديو والصوت ودمجهما في ملف واحد", Toast.LENGTH_LONG).show();
        final Context app = activity.getApplicationContext();
        final String pageReferer = referer == null ? "" : referer;
        final String userAgent = WebSettings.getDefaultUserAgent(activity);
        AsyncTask.execute(() -> {
            File videoTemp = null;
            File audioTemp = null;
            File mergedTemp = null;
            Uri destination = null;
            boolean published = false;
            try {
                File work = new File(app.getCacheDir(), "media_mux");
                if (!work.exists() && !work.mkdirs()) throw new java.io.IOException("تعذر إنشاء مجلد العمل المؤقت");
                videoTemp = File.createTempFile("video_", ".bin", work);
                audioTemp = File.createTempFile("audio_", ".bin", work);
                mergedTemp = File.createTempFile("merged_", ".mp4", work);

                updateProgressStage(app, recordId, 0L, "تنزيل مسار الفيديو");
                long videoBytes = downloadToTemp(video, videoTemp, pageReferer, userAgent, app, recordId, 0L, "تنزيل مسار الفيديو");
                verifySourceTrack(videoTemp, "video/", "رابط الفيديو");
                updateProgressStage(app, recordId, videoBytes, "تنزيل مسار الصوت");
                long audioBytes = downloadToTemp(audio, audioTemp, pageReferer, userAgent, app, recordId, videoBytes, "تنزيل مسار الصوت");
                verifySourceTrack(audioTemp, "audio/", "رابط الصوت");

                updateProgressStage(app, recordId, videoBytes + audioBytes, "دمج مساري الفيديو والصوت");
                muxTracks(videoTemp, audioTemp, mergedTemp);
                verifyMuxedOutput(mergedTemp);
                long mergedBytes = mergedTemp.length();
                if (mergedBytes <= 0) throw new java.io.IOException("ملف الدمج الناتج فارغ");

                updateProgressStage(app, recordId, videoBytes + audioBytes, "حفظ ملف الفيديو النهائي");
                destination = createDestination(app, fileName, "video/mp4");
                if (destination == null) throw new java.io.IOException("تعذر إنشاء ملف MP4 في التنزيلات");
                try (InputStream input = new FileInputStream(mergedTemp);
                     OutputStream output = openDestination(app, destination)) {
                    if (output == null) throw new java.io.IOException("تعذر فتح ملف MP4 النهائي");
                    byte[] buffer = new byte[64 * 1024];
                    int count;
                    long copied = 0L;
                    while ((count = input.read(buffer)) != -1) {
                        output.write(buffer, 0, count);
                        copied += count;
                        if (copied % (1024 * 1024) < buffer.length) updateProgress(app, recordId, copied, mergedBytes);
                    }
                    output.flush();
                    if (copied != mergedBytes) throw new java.io.IOException("نسخ ملف MP4 النهائي لم يكتمل");
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues ready = new ContentValues();
                    ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    app.getContentResolver().update(destination, ready, null, null);
                }
                published = true;
                updateComplete(app, recordId, destination, mergedBytes);
                if (activity != null) {
                    long done = mergedBytes;
                    activity.runOnUiThread(() -> Toast.makeText(activity,
                            "اكتمل دمج الفيديو والصوت في ملف واحد ✓ (" + formatBytes(done) + ")",
                            Toast.LENGTH_LONG).show());
                }
            } catch (Exception error) {
                if (destination != null && !published) {
                    try { app.getContentResolver().delete(destination, null, null); } catch (Exception ignored) {}
                    if ("file".equalsIgnoreCase(destination.getScheme())) {
                        try { new File(destination.getPath()).delete(); } catch (Exception ignored) {}
                    }
                }
                String message = error.getMessage() == null ? "فشل تنزيل أو دمج المسارات" : error.getMessage();
                updateFailed(app, recordId, message);
                if (activity != null) activity.runOnUiThread(() ->
                        Toast.makeText(activity, "تعذر إنشاء فيديو بصوت وصورة: " + message, Toast.LENGTH_LONG).show());
            } finally {
                if (videoTemp != null) videoTemp.delete();
                if (audioTemp != null) audioTemp.delete();
                if (mergedTemp != null) mergedTemp.delete();
            }
        });
    }

    private static boolean isHttpUrl(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    private static boolean isAdaptiveOrLive(String url) {
        String lower = url == null ? "" : url.toLowerCase(Locale.ROOT);
        return lower.contains(".m3u8") || lower.contains(".mpd") || lower.contains(".flv") || lower.contains("pull-");
    }

    private static long downloadToTemp(String url, File target, String referer, String userAgent,
                                       Context app, long recordId, long baseBytes, String stage) throws Exception {
        String cookie = CookieManager.getInstance().getCookie(url);
        Request.Builder builder = new Request.Builder().url(url).get()
                .header("User-Agent", userAgent).header("Accept", "*/*")
                .header("Accept-Encoding", "identity");
        if (cookie != null && !cookie.isEmpty()) builder.header("Cookie", cookie);
        if (isHttpUrl(referer)) builder.header("Referer", referer);
        try (Response response = CLIENT.newCall(builder.build()).execute()) {
            if (!response.isSuccessful()) throw new java.io.IOException("HTTP " + response.code() + " أثناء تنزيل أحد المسارات");
            ResponseBody body = response.body();
            if (body == null) throw new java.io.IOException("استجابة مسار الوسائط فارغة");
            String mime = body.contentType() == null ? "" : body.contentType().toString().toLowerCase(Locale.ROOT);
            if (mime.startsWith("text/html") || mime.startsWith("application/json")
                    || mime.startsWith("text/plain") && body.contentLength() >= 0 && body.contentLength() < 1024) {
                throw new java.io.IOException("الموقع أعاد صفحة ويب بدلاً من مسار الوسائط؛ تحقق من تسجيل الدخول");
            }
            long received = 0L;
            try (InputStream input = body.byteStream(); OutputStream output = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                long lastUpdate = 0L;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    received += count;
                    long now = System.currentTimeMillis();
                    if (now - lastUpdate >= 500) {
                        updateProgressStage(app, recordId, baseBytes + received, stage);
                        lastUpdate = now;
                    }
                }
                output.flush();
                updateProgressStage(app, recordId, baseBytes + received, stage);
            }
            if (received <= 0) throw new java.io.IOException("أحد مسارات الوسائط وصل فارغاً");
            if (body.contentLength() > 0 && received != body.contentLength()) {
                throw new java.io.IOException("أحد مسارات الوسائط لم يكتمل تنزيله");
            }
            return received;
        }
    }

    private static void muxTracks(File videoFile, File audioFile, File outputFile) throws Exception {
        // First try a fast, lossless remux. If the source codecs cannot be
        // written to MP4, retry with broadly compatible H.264/AAC encoding.
        String inputs = "-i " + ffmpegQuote(videoFile.getAbsolutePath())
                + " -i " + ffmpegQuote(audioFile.getAbsolutePath());
        String copy = "-y " + inputs
                + " -map 0:v:0 -map 1:a:0 -c copy -shortest -movflags +faststart "
                + ffmpegQuote(outputFile.getAbsolutePath());
        com.arthenica.ffmpegkit.FFmpegSession session = FFmpegKit.execute(copy);
        if (ReturnCode.isSuccess(session.getReturnCode()) && outputFile.isFile() && outputFile.length() > 0) return;

        outputFile.delete();
        String transcode = "-y " + inputs
                + " -map 0:v:0 -map 1:a:0 -c:v libx264 -preset veryfast -crf 23"
                + " -c:a aac -b:a 192k -shortest -movflags +faststart "
                + ffmpegQuote(outputFile.getAbsolutePath());
        session = FFmpegKit.execute(transcode);
        if (!ReturnCode.isSuccess(session.getReturnCode()) || !outputFile.isFile() || outputFile.length() <= 0) {
            String details = session.getFailStackTrace();
            throw new java.io.IOException("فشل دمج/تحويل مساري الفيديو والصوت: "
                    + (details == null || details.trim().isEmpty()
                    ? String.valueOf(session.getReturnCode()) : details));
        }
    }

    private static String ffmpegQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static int findTrack(MediaExtractor extractor, String prefix) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.containsKey(MediaFormat.KEY_MIME) ? format.getString(MediaFormat.KEY_MIME) : null;
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static int sampleCapacity(MediaFormat format) {
        int size = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                ? format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : 1024 * 1024;
        return Math.max(1024 * 1024, Math.min(size, 16 * 1024 * 1024));
    }

    private static OutputStream openDestination(Context context, Uri destination) throws Exception {
        if ("file".equalsIgnoreCase(destination.getScheme())) {
            return new FileOutputStream(new File(destination.getPath()));
        }
        return context.getContentResolver().openOutputStream(destination, "w");
    }

    private static Uri createDestination(Context context, String name, String mime) throws Exception {
        // Keep the stable Downloads collection for Android/MIUI compatibility.
        // Media type remains explicit in MIME and the filename extension.
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AboEzzat Cast");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            return context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        }
        java.io.File folder = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (folder == null) throw new java.io.IOException("مجلد التنزيلات غير متاح");
        if (!folder.exists() && !folder.mkdirs()) throw new java.io.IOException("تعذر إنشاء مجلد التنزيلات");
        java.io.File file = new java.io.File(folder, name);
        return Uri.fromFile(file);
    }

    private static void verifySourceTrack(File sourceFile, String prefix, String label) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(sourceFile.getAbsolutePath());
            if (findTrack(extractor, prefix) < 0) {
                throw new java.io.IOException(label + " الذي أرسله الموقع لا يحتوي على مسار وسائط صالح؛ نوع الملف أو الرابط غير صحيح");
            }
        } finally {
            try { extractor.release(); } catch (Exception ignored) {}
        }
    }

    private static void verifyMuxedOutput(File outputFile) throws Exception {
        MediaExtractor check = new MediaExtractor();
        try {
            check.setDataSource(outputFile.getAbsolutePath());
            boolean hasVideo = findTrack(check, "video/") >= 0;
            boolean hasAudio = findTrack(check, "audio/") >= 0;
            if (!hasVideo || !hasAudio) {
                throw new java.io.IOException("فحص الملف النهائي فشل: "
                        + (hasVideo ? "" : "مسار الفيديو مفقود ")
                        + (hasAudio ? "" : "مسار الصوت مفقود"));
            }
        } finally {
            try { check.release(); } catch (Exception ignored) {}
        }
    }

    private static void updateProgress(Context context, long id, long bytes, long total) {
        JSONObject item = findItem(context, id);
        if (item == null) return;
        try {
            item.put("bytes", bytes);
            item.put("total", total);
            item.put("progress", total > 0 ? (int) Math.min(99, bytes * 100L / total) : -1);
            item.put("status", "downloading");
            saveItem(context, item);
            postDownloadNotification(context, item);
        } catch (Exception ignored) {}
    }

    private static void updateProgressStage(Context context, long id, long bytes, String stage) {
        JSONObject item = findItem(context, id);
        if (item == null) return;
        try {
            item.put("bytes", bytes);
            item.put("total", -1L);
            item.put("progress", -1);
            item.put("stage", stage == null ? "جارٍ العمل" : stage);
            item.put("status", "downloading");
            saveItem(context, item);
        } catch (Exception ignored) {}
    }

    private static void updateComplete(Context context, long id, Uri uri, long bytes) {
        JSONObject item = findItem(context, id);
        if (item == null) return;
        try {
            item.put("uri", uri.toString());
            item.put("bytes", bytes);
            item.put("total", bytes);
            item.put("progress", 100);
            item.put("status", "complete");
            saveItem(context, item);
            postDownloadNotification(context, item);
        } catch (Exception ignored) {}
    }

    private static void updateFailed(Context context, long id, String error) {
        JSONObject item = findItem(context, id);
        if (item == null) return;
        try {
            item.put("status", "failed");
            item.put("error", error);
            item.put("progress", 0);
            saveItem(context, item);
            postDownloadNotification(context, item);
            String operation = item.optString("operation", "direct-download");
            String phase = "mp3".equals(operation) ? "استخراج وتحويل الصوت إلى MP3"
                    : "mux".equals(operation) ? "تنزيل ودمج مسارات الفيديو والصوت"
                    : "تنزيل الوسائط من المتصفح";
            DownloadDiagnostics.record(context, item, phase, error);
        } catch (Exception ignored) {}
    }

    private static final String DOWNLOAD_CHANNEL = "aboadam_download_progress";
    private static final String COMPLETE_CHANNEL = "aboadam_download_complete";

    private static void requestNotificationPermission(Activity activity) {
        if (activity == null || Build.VERSION.SDK_INT < 33) return;
        try {
            if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7082);
            }
        } catch (Exception ignored) {}
    }

    private static void postDownloadNotification(Context context, JSONObject item) {
        if (context == null || item == null) return;
        try {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (manager.getNotificationChannel(DOWNLOAD_CHANNEL) == null) manager.createNotificationChannel(new NotificationChannel(DOWNLOAD_CHANNEL, "تنزيلات AboAdam Cast", NotificationManager.IMPORTANCE_LOW));
                if (manager.getNotificationChannel(COMPLETE_CHANNEL) == null) manager.createNotificationChannel(new NotificationChannel(COMPLETE_CHANNEL, "اكتمال التنزيلات", NotificationManager.IMPORTANCE_DEFAULT));
            }
            long id = item.optLong("id", System.currentTimeMillis());
            int notificationId = 0x20000000 | (int) (id & 0x0fffffffL);
            String title = item.optString("title", item.optString("file", "ملف"));
            String status = item.optString("status", "downloading");
            String mime = item.optString("mime", "application/octet-stream");
            long bytes = item.optLong("bytes", 0L);
            long total = item.optLong("total", -1L);
            int progress = item.optInt("progress", -1);
            boolean complete = "complete".equals(status);
            boolean failed = "failed".equals(status);
            Intent openIntent;
            if (complete) {
                openIntent = new Intent(Intent.ACTION_VIEW);
                Uri fileUri = Uri.parse(item.optString("uri", ""));
                if ("file".equalsIgnoreCase(fileUri.getScheme())) fileUri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", new File(fileUri.getPath()));
                openIntent.setDataAndType(fileUri, mime);
                openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                openIntent = new Intent(context, MainActivity.class);
                openIntent.putExtra("open_downloads", true);
                openIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            }
            PendingIntent contentIntent = PendingIntent.getActivity(context, notificationId, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            String message;
            if (complete) message = "اكتمل التنزيل • " + formatBytes(bytes) + " — اضغط لفتح الملف";
            else if (failed) message = "فشل التنزيل: " + item.optString("error", "سبب غير محدد");
            else {
                String stage = item.optString("stage", "");
                message = (stage.isEmpty() ? "جارٍ التنزيل" : stage) + " • " + formatBytes(bytes);
                if (total > 0) message += " من " + formatBytes(total);
            }
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(context, complete || failed ? COMPLETE_CHANNEL : DOWNLOAD_CHANNEL) : new Notification.Builder(context);
            builder.setSmallIcon(context.getApplicationInfo().icon).setContentTitle((complete ? "اكتمل تنزيل " : failed ? "تعذر تنزيل " : "جارٍ تنزيل ") + title).setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message)).setContentIntent(contentIntent).setOnlyAlertOnce(true).setAutoCancel(complete || failed).setOngoing(!complete && !failed).setShowWhen(true).setWhen(item.optLong("created", System.currentTimeMillis()));
            if (!complete && !failed) {
                if (total > 0 && progress >= 0) builder.setProgress(100, Math.min(99, Math.max(0, progress)), false);
                else builder.setProgress(0, 0, true);
            } else if (complete) builder.setProgress(100, 100, false);
            if (Build.VERSION.SDK_INT < 26) builder.setPriority(complete || failed ? Notification.PRIORITY_DEFAULT : Notification.PRIORITY_LOW);
            manager.notify(notificationId, builder.build());
        } catch (Exception error) { android.util.Log.w("AboAdamDownload", "Could not update download notification", error); }
    }
    private static synchronized JSONObject findItem(Context context, long id) {
        JSONArray items = readItems(context);
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && item.optLong("id", -1) == id) return item;
        }
        return null;
    }

    private static synchronized void saveItem(Context context, JSONObject updated) {
        JSONArray old = readItems(context);
        JSONArray next = new JSONArray();
        boolean found = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject item = old.optJSONObject(i);
            if (item == null) continue;
            if (item.optLong("id", -1) == updated.optLong("id", -2)) {
                next.put(updated);
                found = true;
            } else next.put(item);
        }
        if (!found) next.put(updated);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, next.toString()).apply();
    }

    private static JSONArray readItems(Context context) {
        try { return new JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]")); }
        catch (Exception ignored) { return new JSONArray(); }
    }

    static void deleteFile(Context context, JSONObject item) {
        String value = item == null ? "" : item.optString("uri", "");
        if (!value.isEmpty()) {
            try { context.getContentResolver().delete(Uri.parse(value), null, null); } catch (Exception ignored) {}
        }
    }

    private static String safeFileBase(String value) {
        String name = value == null ? "" : value.trim();
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        name = name.replaceAll("\\s+", " ").trim();
        if (name.isEmpty()) name = "AboEzzat_Download";
        if (name.length() > 90) name = name.substring(0, 90).trim();
        return name;
    }

    private static String extensionFromUrl(String url) {
        try {
            String path = Uri.parse(url).getPath();
            if (path == null) return "";
            int dot = path.lastIndexOf('.');
            if (dot < 0) return "";
            String ext = path.substring(dot).toLowerCase(Locale.ROOT);
            return ext.matches("\\.[a-z0-9]{2,7}") ? ext : "";
        } catch (Exception ignored) { return ""; }
    }

    private static String normalizeMime(String hinted, String ext, String type) {
        if (hinted != null && !hinted.trim().isEmpty() && !hinted.contains("*")
                && !hinted.equalsIgnoreCase("application/octet-stream")) {
            int semi = hinted.indexOf(';');
            return (semi >= 0 ? hinted.substring(0, semi) : hinted).trim().toLowerCase(Locale.ROOT);
        }
        if (!ext.isEmpty()) {
            String guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.substring(1));
            if (guessed != null) return guessed;
        }
        return "image".equals(type) ? "image/jpeg" : "audio".equals(type) ? "audio/mpeg" : "video/mp4";
    }

    private static String extensionForMime(String mime, String type) {
        String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        if (ext != null && !ext.isEmpty()) return "." + ext;
        return "image".equals(type) ? ".jpg" : "audio".equals(type) ? ".mp3" : ".mp4";
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
