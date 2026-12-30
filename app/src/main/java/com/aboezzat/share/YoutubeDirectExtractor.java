package com.aboezzat.share;

import android.net.Uri;
import android.util.Log;
import android.webkit.CookieManager;

import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Extracts real, short-lived YouTube media URLs on the sender phone.
 *
 * Audio selection deliberately prefers an available Arabic dub/track, then the
 * video's original audio, and only then other available tracks. Video selection
 * prefers the highest resolution up to 1080p to avoid needlessly sending a
 * 1440p/4K rendition that commonly causes buffering or decoder overload on TVs.
 */
public final class YoutubeDirectExtractor {
    public interface Callback {
        void onSuccess(String videoUrl, String audioUrl, String title, String quality);
        default void onSuccess(String videoUrl, String audioUrl, String title, String quality,
                               String userAgent) {
            onSuccess(videoUrl, audioUrl, title, quality);
        }
        void onError(String reason);
    }

    private static final String TAG = "CastYoutubeExtractor";
    private static final String STREAM_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0";
    private static final int MAX_STABLE_HEIGHT = 1080;

    /** Must match the fallback UA used by the extractor for googlevideo playback. */
    public static String getStreamUserAgent() {
        String current = extractionUserAgent.get();
        return current == null || current.trim().isEmpty() ? streamRequestUserAgent : current;
    }
    // Do not serialize page extractions: a slow/stale video must not block the
    // newest YouTube page after the user navigates to another video.
    private static final ExecutorService WORKER = Executors.newFixedThreadPool(3);
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(true).followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS).build();
    private static volatile boolean initialized;
    private static volatile String streamRequestUserAgent = STREAM_USER_AGENT;
    private static final ThreadLocal<String> extractionUserAgent = new ThreadLocal<>();
    // Per-extraction WebView session snapshot. Never persisted or logged, and only
    // attached to requests whose host is youtube.com or one of its subdomains.
    private static final ThreadLocal<String> extractionCookies = new ThreadLocal<>();
    // Safe per-request telemetry only; never stores or logs cookie values.
    private static final ThreadLocal<Boolean> youtubeCookieHeaderSent = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> youtubePlayerAuthHeaderSent = new ThreadLocal<>();

    private static String sessionDiagnostic(boolean snapshotPresent) {
        return "[YouTube session: cookie snapshot=" + (snapshotPresent ? "present" : "missing")
                + ", cookie header attached=" + Boolean.TRUE.equals(youtubeCookieHeaderSent.get())
                + ", player API session auth attached="
                + Boolean.TRUE.equals(youtubePlayerAuthHeaderSent.get()) + "]";
    }

    private static String cookieValue(String cookies, String wantedName) {
        if (cookies == null || cookies.isEmpty()) return null;
        for (String part : cookies.split(";")) {
            int separator = part.indexOf('=');
            if (separator <= 0) continue;
            String name = part.substring(0, separator).trim();
            if (wantedName.equals(name)) {
                String value = part.substring(separator + 1).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /**
     * YouTube's Innertube player API may be hosted on youtubei.googleapis.com,
     * which is outside the .youtube.com cookie domain. Forwarding the raw browser
     * Cookie header there is both incorrect and unsafe. Instead, use Google's
     * documented browser-session proof header derived from the user's SAPISID
     * cookie, scoped to the YouTube origin. The cookie and derived hash are never
     * persisted or logged.
     */
    private static String buildYouTubeSessionAuthorization(String cookies) {
        String timestamp = String.valueOf(System.currentTimeMillis() / 1000L);
        String origin = "https://www.youtube.com";
        StringBuilder authorization = new StringBuilder();
        appendSessionProof(authorization, cookies, "SAPISID", "SAPISIDHASH", timestamp, origin);
        appendSessionProof(authorization, cookies, "__Secure-1PAPISID",
                "SAPISID1PHASH", timestamp, origin);
        appendSessionProof(authorization, cookies, "__Secure-3PAPISID",
                "SAPISID3PHASH", timestamp, origin);
        return authorization.length() == 0 ? null : authorization.toString();
    }

    private static void appendSessionProof(StringBuilder output, String cookies,
                                           String cookieName, String proofName,
                                           String timestamp, String origin) {
        String secret = cookieValue(cookies, cookieName);
        if (secret == null) return;
        try {
            String input = timestamp + " " + secret + " " + origin;
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            if (output.length() > 0) output.append(' ');
            output.append(proofName).append(' ').append(timestamp)
                    .append('_').append(hex);
        } catch (Exception ignored) {
            // A missing SHA-1 provider must not break ordinary anonymous extraction.
        }
    }

    private YoutubeDirectExtractor() {}

    private static synchronized void initialize() {
        if (initialized) return;
        NewPipe.init(new Downloader() {
            @Override
            public org.schabi.newpipe.extractor.downloader.Response execute(Request request)
                    throws IOException, ReCaptchaException {
                okhttp3.Request.Builder builder = new okhttp3.Request.Builder().url(request.url());
                boolean hasUserAgent = false;
                for (Map.Entry<String, List<String>> header : request.headers().entrySet()) {
                    if (header.getKey() == null || header.getValue() == null) continue;
                    if ("user-agent".equalsIgnoreCase(header.getKey())) {
                        hasUserAgent = true;
                        if (!header.getValue().isEmpty() && header.getValue().get(0) != null
                                && !header.getValue().get(0).trim().isEmpty()) {
                            streamRequestUserAgent = header.getValue().get(0).trim();
                            extractionUserAgent.set(header.getValue().get(0).trim());
                        }
                    }
                    for (String value : header.getValue()) builder.addHeader(header.getKey(), value);
                }
                if (!hasUserAgent) {
                    streamRequestUserAgent = STREAM_USER_AGENT;
                    extractionUserAgent.set(STREAM_USER_AGENT);
                    builder.header("User-Agent", STREAM_USER_AGENT);
                }
                String requestHost = Uri.parse(request.url()).getHost();
                String normalizedHost = requestHost == null ? ""
                        : requestHost.toLowerCase(Locale.ROOT);
                String sessionCookies = extractionCookies.get();
                boolean youtubeWebHost = normalizedHost.equals("youtube.com")
                        || normalizedHost.endsWith(".youtube.com");
                boolean youtubePlayerApiHost = normalizedHost.equals("youtubei.googleapis.com");
                if (youtubeWebHost && sessionCookies != null && !sessionCookies.isEmpty()) {
                    builder.header("Cookie", sessionCookies);
                    youtubeCookieHeaderSent.set(true);
                }
                if ((youtubeWebHost || youtubePlayerApiHost)
                        && sessionCookies != null && !sessionCookies.isEmpty()) {
                    String authorization = buildYouTubeSessionAuthorization(sessionCookies);
                    if (authorization != null) {
                        builder.header("Authorization", authorization);
                        builder.header("X-Origin", "https://www.youtube.com");
                        builder.header("Origin", "https://www.youtube.com");
                        builder.header("Referer", "https://www.youtube.com/");
                        builder.header("X-Goog-AuthUser", "0");
                        youtubePlayerAuthHeaderSent.set(true);
                    }
                }
                String method = request.httpMethod();
                if ("POST".equalsIgnoreCase(method)) {
                    byte[] data = request.dataToSend();
                    builder.post(RequestBody.create(data == null ? new byte[0] : data,
                            MediaType.parse("application/octet-stream")));
                } else if ("HEAD".equalsIgnoreCase(method)) {
                    builder.head();
                } else {
                    builder.get();
                }
                try (okhttp3.Response response = HTTP.newCall(builder.build()).execute()) {
                    String body = response.body() == null ? "" : response.body().string();
                    return new org.schabi.newpipe.extractor.downloader.Response(
                            response.code(), response.message(), response.headers().toMultimap(),
                            body, response.request().url().toString());
                }
            }
        });
        initialized = true;
    }

    public static void extract(String pageUrl, Callback callback) {
        extract(pageUrl, null, callback);
    }

    public static void extract(String pageUrl, String youtubeCookies, Callback callback) {
        if (callback == null) return;
        final String safeCookies = sanitizeSessionCookies(youtubeCookies);
        WORKER.execute(() -> {
            youtubeCookieHeaderSent.set(false);
            youtubePlayerAuthHeaderSent.set(false);
            if (safeCookies != null) extractionCookies.set(safeCookies);
            try {
                String canonicalPageUrl = normalizeYouTubePageUrl(pageUrl);
                if (canonicalPageUrl == null) {
                    throw new IOException("الرابط المرسل من YouTube ليس صفحة فيديو؛ تم استلام رابط إحصائيات أو رابط غير صالح");
                }
                initialize();
                StreamInfo info = StreamInfo.getInfo(canonicalPageUrl);

                String videoUrl = null;
                String audioUrl = null;
                String quality = "غير محددة";

                // Running YouTube LIVE streams are not ordinary video renditions.
                // NewPipe exposes their playable HLS manifest separately; the raw
                // video-only/audio DASH entries can be transport fragments and are
                // explicitly documented as not playable for running live streams.
                // Send the manifest as one item so Receiver/Media3 can keep its
                // audio/video playlists synchronized while the broadcast continues.
                if (info.getStreamType() == StreamType.LIVE_STREAM) {
                    String liveHlsUrl = info.getHlsUrl();
                    if (isHttp(liveHlsUrl)) {
                        videoUrl = liveHlsUrl;
                        quality = "بث مباشر HLS";
                    } else {
                        String liveDashUrl = info.getDashMpdUrl();
                        if (isHttp(liveDashUrl)) {
                            videoUrl = liveDashUrl;
                            quality = "بث مباشر DASH احتياطي";
                        }
                    }
                    if (videoUrl == null) {
                        throw new IOException("تعذر استخراج قائمة تشغيل HLS صالحة لبث YouTube المباشر");
                    }
                } else {
                List<VideoStream> videoOnly = new ArrayList<>(info.getVideoOnlyStreams());
                videoOnly.removeIf(stream -> !isUsableVideoStream(stream)
                        || !stream.isUrl() || stream.getContent() == null
                        || !isHttp(stream.getContent()));

                List<AudioStream> audioStreams = new ArrayList<>(info.getAudioStreams());
                audioStreams.removeIf(stream -> stream == null || !stream.isUrl()
                        || stream.getContent() == null || !isHttp(stream.getContent()));

                if (!videoOnly.isEmpty() && !audioStreams.isEmpty()) {
                    VideoStream video = chooseStableVideo(videoOnly);
                    AudioStream audio = choosePreferredAudio(audioStreams);
                    videoUrl = video.getContent();
                    audioUrl = audio.getContent();
                    quality = video.getResolution() + " (صوت عربي مفضل + فيديو منفصل)";
                    Log.i(TAG, "Selected YouTube audio: language="
                            + audioLanguage(audio) + ", trackType=" + audio.getAudioTrackType()
                            + ", bitrate=" + audio.getAverageBitrate());
                } else {
                    // Progressive renditions already contain both video and audio.
                    // Use the best stable progressive rendition if separate tracks
                    // are not both available.
                    List<VideoStream> combined = new ArrayList<>(info.getVideoStreams());
                    combined.removeIf(stream -> !isUsableVideoStream(stream)
                            || !stream.isUrl() || stream.getContent() == null
                            || !isHttp(stream.getContent()));
                    if (!combined.isEmpty()) {
                        VideoStream selected = chooseStableVideo(combined);
                        videoUrl = selected.getContent();
                        quality = selected.getResolution() + " (صوت وصورة مدمجان)";
                    } else if (info.getHlsUrl() != null && isHttp(info.getHlsUrl())) {
                        videoUrl = info.getHlsUrl();
                        quality = "HLS تلقائي";
                    }
                }
                }

                if (videoUrl == null) throw new IOException(
                        "لم يتوفر رابط فيديو مباشر قابل للتشغيل لهذا الفيديو");
                final String resultVideo = videoUrl;
                final String resultAudio = audioUrl;
                final String title = info.getName();
                final String selectedQuality = quality;
                final String selectedUserAgent = getStreamUserAgent();
                new android.os.Handler(android.os.Looper.getMainLooper()).post(
                        () -> callback.onSuccess(resultVideo, resultAudio, title, selectedQuality,
                                selectedUserAgent));
            } catch (Throwable error) {
                Log.e(TAG, "Sender-side YouTube extraction failed", error);
                String message = error.getMessage();
                final String reason = (message == null || message.trim().isEmpty()
                        ? "تعذر استخراج رابط مباشر" : message)
                        + "\\n" + sessionDiagnostic(safeCookies != null);
                new android.os.Handler(android.os.Looper.getMainLooper()).post(
                        () -> callback.onError(reason));
            } finally {
                extractionCookies.remove();
                extractionUserAgent.remove();
                youtubeCookieHeaderSent.remove();
                youtubePlayerAuthHeaderSent.remove();
            }
        });
    }

    public static final class QualityOption {
        public final String videoUrl;
        public final String audioUrl;
        public final String title;
        public final String quality;

        public QualityOption(String videoUrl, String audioUrl, String title, String quality) {
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.title = title;
            this.quality = quality;
        }
    }

    public interface QualityCallback {
        void onSuccess(List<QualityOption> options);
        void onError(String reason);
    }

    /**
     * Return one playable option for every distinct YouTube resolution exposed by
     * NewPipe. Video-only renditions are paired with the preferred audio track.
     * The existing extract() API remains unchanged for callers that want one
     * stable default rendition.
     */
    public static void extractAvailableQualities(String pageUrl, QualityCallback callback) {
        extractAvailableQualities(pageUrl, null, callback);
    }

    /**
     * Uses the current, user-owned YouTube WebView cookie snapshot when available.
     * Cookies stay in this worker thread for this extraction only; the no-cookie
     * overload remains a safe fallback for callers without a browser session.
     */
    public static void extractAvailableQualities(String pageUrl, String youtubeCookies,
                                                  QualityCallback callback) {
        if (callback == null) return;
        final String safeCookies = sanitizeSessionCookies(youtubeCookies);
        WORKER.execute(() -> {
            youtubeCookieHeaderSent.set(false);
            youtubePlayerAuthHeaderSent.set(false);
            if (safeCookies != null) extractionCookies.set(safeCookies);
            try {
                String canonicalPageUrl = normalizeYouTubePageUrl(pageUrl);
                if (canonicalPageUrl == null) {
                    throw new IOException("رابط YouTube غير صالح أو ليس صفحة فيديو");
                }
                initialize();
                StreamInfo info = StreamInfo.getInfo(canonicalPageUrl);
                List<QualityOption> options = new ArrayList<>();

                if (info.getStreamType() == StreamType.LIVE_STREAM) {
                    String liveUrl = isHttp(info.getHlsUrl()) ? info.getHlsUrl() : info.getDashMpdUrl();
                    if (!isHttp(liveUrl)) throw new IOException("تعذر استخراج رابط بث YouTube مباشر");
                    // Keep the master playlist as the safest default: it owns live A/V
                    // synchronization and lets Media3 adapt without stale rendition URLs.
                    options.add(new QualityOption(liveUrl, null, info.getName(), "بث مباشر تلقائي"));
                    if (isHttp(info.getHlsUrl())) {
                        List<QualityOption> verifiedLiveQualities =
                                extractVerifiedLiveHlsQualities(info.getHlsUrl(), info.getName());
                        options.addAll(verifiedLiveQualities);
                    }
                } else {
                    List<VideoStream> videoOnly = new ArrayList<>(info.getVideoOnlyStreams());
                    videoOnly.removeIf(stream -> !isUsableVideoStream(stream)
                            || !stream.isUrl() || !isHttp(stream.getContent()));
                    List<AudioStream> audioStreams = new ArrayList<>(info.getAudioStreams());
                    audioStreams.removeIf(stream -> stream == null || !stream.isUrl()
                            || !isHttp(stream.getContent()));

                    boolean separateAudio = !videoOnly.isEmpty() && !audioStreams.isEmpty();
                    List<VideoStream> candidates;
                    String audioUrl = null;
                    if (separateAudio) {
                        candidates = videoOnly;
                        audioUrl = choosePreferredAudio(audioStreams).getContent();
                    } else {
                        candidates = new ArrayList<>(info.getVideoStreams());
                        candidates.removeIf(stream -> !isUsableVideoStream(stream)
                                || !stream.isUrl() || !isHttp(stream.getContent()));
                    }

                    List<VideoStream> selected = chooseDistinctStableQualities(candidates);
                    for (VideoStream stream : selected) {
                        String resolution = stream.getResolution();
                        if (resolution == null || resolution.trim().isEmpty()) {
                            int height = videoHeight(stream);
                            resolution = height > 0 ? height + "p" : "جودة متاحة";
                        }
                        String label = resolution + (separateAudio
                                ? " (الصوت المفضل مرفق)" : " (صوت وصورة)");
                        options.add(new QualityOption(stream.getContent(), audioUrl,
                                info.getName(), label));
                    }

                    if (options.isEmpty() && isHttp(info.getHlsUrl())) {
                        options.add(new QualityOption(info.getHlsUrl(), null,
                                info.getName(), "HLS تلقائي"));
                    }
                }

                if (options.isEmpty()) throw new IOException("لم تتوفر جودات فيديو قابلة للتشغيل");
                final List<QualityOption> result = options;
                new android.os.Handler(android.os.Looper.getMainLooper()).post(
                        () -> callback.onSuccess(result));
            } catch (Throwable error) {
                Log.e(TAG, "YouTube quality extraction failed", error);
                String message = error.getMessage();
                final String reason = (message == null || message.trim().isEmpty()
                        ? "تعذر استخراج جودات الفيديو" : message)
                        + "\\n" + sessionDiagnostic(safeCookies != null);
                new android.os.Handler(android.os.Looper.getMainLooper()).post(
                        () -> callback.onError(reason));
            } finally {
                extractionCookies.remove();
                youtubeCookieHeaderSent.remove();
                youtubePlayerAuthHeaderSent.remove();
            }
        });
    }

    public static String getWebViewSessionCookies() {
        try {
            CookieManager manager = CookieManager.getInstance();
            manager.flush();
            return sanitizeSessionCookies(manager.getCookie("https://www.youtube.com"));
        } catch (Exception ignored) { return null; }
    }

    private static String sanitizeSessionCookies(String cookies) {
        if (cookies == null) return null;
        String value = cookies.trim();
        if (value.isEmpty() || value.length() > 8192
                || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) return null;
        return value;
    }

    private static List<VideoStream> chooseDistinctStableQualities(List<VideoStream> streams) {
        List<VideoStream> candidates = new ArrayList<>(streams);
        if (candidates.isEmpty()) return candidates;
        boolean hasAtOrBelowCeiling = false;
        int lowestAboveCeiling = Integer.MAX_VALUE;
        for (VideoStream stream : candidates) {
            int height = videoHeight(stream);
            if (height > 0 && height <= MAX_STABLE_HEIGHT) hasAtOrBelowCeiling = true;
            else if (height > MAX_STABLE_HEIGHT && height < lowestAboveCeiling) {
                lowestAboveCeiling = height;
            }
        }
        if (hasAtOrBelowCeiling) {
            candidates.removeIf(stream -> videoHeight(stream) > MAX_STABLE_HEIGHT);
        } else if (lowestAboveCeiling != Integer.MAX_VALUE) {
            final int fallbackHeight = lowestAboveCeiling;
            candidates.removeIf(stream -> videoHeight(stream) != fallbackHeight);
        }
        candidates.sort(Comparator
                .comparingInt(YoutubeDirectExtractor::videoHeight).reversed()
                .thenComparing(Comparator.comparingInt(VideoStream::getBitrate).reversed())
                .thenComparing(Comparator.comparingInt(VideoStream::getFps).reversed()));
        List<VideoStream> result = new ArrayList<>();
        List<Integer> seenHeights = new ArrayList<>();
        for (VideoStream stream : candidates) {
            int height = videoHeight(stream);
            if (height > 0 && seenHeights.contains(height)) continue;
            if (height > 0) seenHeights.add(height);
            result.add(stream);
        }
        return result;
    }

    /**
     * Prefer the highest available rendition at or below 1080p. If YouTube only
     * exposes resolutions above that ceiling, choose the lowest above-ceiling
     * rendition rather than jumping straight to 4K.
     */
    /**
     * Extract only independently playable, audio/video-muxed HLS renditions from a
     * running LIVE master playlist. YouTube may advertise DASH transport tracks or
     * HLS variants that depend on a separate AUDIO group; those are deliberately
     * omitted because opening them alone can produce silent or broken playback.
     * The master playlist remains available as the always-valid adaptive option.
     */
    private static List<QualityOption> extractVerifiedLiveHlsQualities(
            String masterUrl, String title) {
        List<QualityOption> result = new ArrayList<>();
        okhttp3.Request masterRequest = new okhttp3.Request.Builder().url(masterUrl)
                .header("User-Agent", getStreamUserAgent())
                .header("Referer", "https://www.youtube.com/")
                .header("Origin", "https://www.youtube.com")
                .header("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,*/*")
                .get().build();
        try (okhttp3.Response response = HTTP.newCall(masterRequest).execute()) {
            if (!response.isSuccessful() || response.body() == null) return result;
            String body = response.body().string();
            if (body.length() > 1024 * 1024 || !body.startsWith("#EXTM3U")
                    || !body.contains("#EXT-X-STREAM-INF")) return result;
            java.net.URI base = new java.net.URI(masterUrl);
            String pendingInfo = null;
            for (String raw : body.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    pendingInfo = line.substring("#EXT-X-STREAM-INF:".length());
                    continue;
                }
                if (pendingInfo == null || line.isEmpty() || line.startsWith("#")) continue;
                String info = pendingInfo;
                pendingInfo = null;
                // A rendition tied to an external audio group is not a complete
                // standalone source. Keep it behind the working adaptive master.
                if (info.matches("(?is).*\\bAUDIO\\s*=\\s*[\"'][^\"']+[\"'].*")) continue;
                java.util.regex.Matcher codecs = java.util.regex.Pattern
                        .compile("(?i)CODECS\\s*=\\s*[\"']([^\"']+)[\"']").matcher(info);
                if (!codecs.find()) continue;
                String codecList = codecs.group(1);
                boolean hasVideoCodec = codecList.matches("(?is).*(avc1|avc3|vp09|vp9|av01|hvc1|hev1).*");
                boolean hasAudioCodec = codecList.matches("(?is).*(mp4a|ac-3|ec-3|opus|mp3).*");
                if (!hasVideoCodec || !hasAudioCodec) continue;
                try {
                    java.net.URI resolved = base.resolve(line);
                    String scheme = resolved.getScheme();
                    if (resolved.getHost() == null || resolved.getUserInfo() != null
                            || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) continue;
                    String variantUrl = resolved.toString();
                    // Relative variant URIs sometimes inherit the signed query on
                    // the master URL; retain it only when the child has no query.
                    if (resolved.getRawQuery() == null && base.getRawQuery() != null) {
                        variantUrl += "?" + base.getRawQuery();
                    }
                    okhttp3.Request variantRequest = new okhttp3.Request.Builder().url(variantUrl)
                            .header("User-Agent", getStreamUserAgent())
                            .header("Referer", "https://www.youtube.com/")
                            .header("Origin", "https://www.youtube.com")
                            .header("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,*/*")
                            .get().build();
                    try (okhttp3.Response variantResponse = HTTP.newCall(variantRequest).execute()) {
                        if (!variantResponse.isSuccessful() || variantResponse.body() == null) continue;
                        String playlist = variantResponse.body().string();
                        if (playlist.length() > 1024 * 1024 || !playlist.startsWith("#EXTM3U")
                                || playlist.contains("#EXT-X-STREAM-INF")
                                || !(playlist.contains("#EXTINF:")
                                || playlist.contains("#EXT-X-PART:")
                                || playlist.contains("#EXT-X-PRELOAD-HINT:"))) continue;
                    }
                    java.util.regex.Matcher resolution = java.util.regex.Pattern
                            .compile("(?i)RESOLUTION\\s*=\\s*\\d+x(\\d+)").matcher(info);
                    java.util.regex.Matcher bandwidth = java.util.regex.Pattern
                            .compile("(?i)BANDWIDTH\\s*=\\s*(\\d+)").matcher(info);
                    String label;
                    if (resolution.find()) {
                        label = resolution.group(1) + "p";
                    } else if (bandwidth.find()) {
                        long bits = Long.parseLong(bandwidth.group(1));
                        label = String.format(Locale.US, "%.1f Mbps", bits / 1000000.0);
                    } else {
                        label = "جودة بث مباشر";
                    }
                    boolean duplicate = false;
                    for (QualityOption existing : result) {
                        if (variantUrl.equals(existing.videoUrl)) { duplicate = true; break; }
                    }
                    if (!duplicate) result.add(new QualityOption(
                            variantUrl, null, title, label + " • HLS مباشر"));
                    if (result.size() >= 12) break;
                } catch (Exception invalidVariant) {
                    Log.d(TAG, "Skipping an unplayable YouTube LIVE HLS rendition");
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not enumerate YouTube LIVE HLS renditions; adaptive master remains available",
                    error);
        }
        result.sort(Comparator.comparingInt(YoutubeDirectExtractor::liveQualityHeight).reversed());
        return result;
    }

    private static int liveQualityHeight(QualityOption option) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?i)(\\d+)p").matcher(option.quality == null ? "" : option.quality);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    // NewPipe can expose separate audio renditions alongside video renditions.
    // Never allow an audio/webm (or other audio MIME) URL into the video slot:
    // Receiver then labels it as a video request and Media3 remains IDLE after
    // receiving audio-only bytes. Unknown MIME is retained for extractor versions
    // that do not publish a format label; explicit audio MIME is always rejected.
    private static boolean isUsableVideoStream(VideoStream stream) {
        if (stream == null || stream.getContent() == null) return false;
        try {
            if (stream.getFormat() != null) {
                String mime = stream.getFormat().getMimeType();
                if (mime != null && !mime.trim().isEmpty()
                        && mime.toLowerCase(Locale.ROOT).startsWith("audio/")) {
                    Log.w(TAG, "Rejecting audio-only rendition from video candidates: " + mime);
                    return false;
                }
            }
        } catch (Exception ignored) { }
        return true;
    }

    private static VideoStream chooseStableVideo(List<VideoStream> streams) {
        List<VideoStream> atOrBelowCeiling = new ArrayList<>();
        int lowestAboveCeiling = Integer.MAX_VALUE;
        for (VideoStream stream : streams) {
            int height = videoHeight(stream);
            if (height > 0 && height <= MAX_STABLE_HEIGHT) {
                atOrBelowCeiling.add(stream);
            } else if (height > MAX_STABLE_HEIGHT && height < lowestAboveCeiling) {
                lowestAboveCeiling = height;
            }
        }

        List<VideoStream> candidates = atOrBelowCeiling;
        if (candidates.isEmpty() && lowestAboveCeiling != Integer.MAX_VALUE) {
            candidates = new ArrayList<>();
            for (VideoStream stream : streams) {
                if (videoHeight(stream) == lowestAboveCeiling) candidates.add(stream);
            }
        }
        if (candidates.isEmpty()) candidates = streams;

        candidates.sort(Comparator
                .comparingInt(YoutubeDirectExtractor::videoHeight).reversed()
                .thenComparing(Comparator.comparingInt(VideoStream::getBitrate).reversed())
                .thenComparing(Comparator.comparingInt(VideoStream::getFps).reversed()));
        return candidates.get(0);
    }

    /**
     * User preference: Arabic audio first, then the original-language track.
     * Bitrate is used only to choose the best rendition within the same priority.
     */
    private static AudioStream choosePreferredAudio(List<AudioStream> streams) {
        List<AudioStream> candidates = new ArrayList<>(streams);
        candidates.sort(Comparator
                .comparingInt(YoutubeDirectExtractor::audioPriority)
                .thenComparing(Comparator.comparingInt(AudioStream::getAverageBitrate).reversed()));
        return candidates.get(0);
    }

    private static int audioPriority(AudioStream stream) {
        if (isArabicAudio(stream)) return 0;
        if (stream.getAudioTrackType() == AudioTrackType.ORIGINAL) return 1;
        return 2;
    }

    private static boolean isArabicAudio(AudioStream stream) {
        if (stream == null) return false;
        Locale locale = stream.getAudioLocale();
        if (locale != null && "ar".equalsIgnoreCase(locale.getLanguage())) return true;

        String name = stream.getAudioTrackName();
        if (name != null) {
            String normalized = name.toLowerCase(Locale.ROOT);
            if (normalized.contains("arab") || normalized.contains("العربية")
                    || normalized.contains("عربي")) return true;
        }

        String id = stream.getAudioTrackId();
        if (id != null && id.toLowerCase(Locale.ROOT)
                .matches(".*(?:^|[._-])ar(?:[._-]|$).*")) return true;
        return false;
    }

    private static String audioLanguage(AudioStream stream) {
        if (stream.getAudioLocale() != null) return stream.getAudioLocale().toLanguageTag();
        if (stream.getAudioTrackName() != null) return stream.getAudioTrackName();
        if (stream.getAudioTrackId() != null) return stream.getAudioTrackId();
        return "unknown";
    }

    private static int videoHeight(VideoStream stream) {
        if (stream == null) return 0;
        int height = stream.getHeight();
        if (height > 0) return height;
        return resolutionNumber(stream);
    }

    private static int resolutionNumber(VideoStream stream) {
        String value = stream.getResolution();
        if (value == null) return 0;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d+)").matcher(value);
        return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
    }

    /**
     * Some Android share sources expose YouTube's internal QoE telemetry request
     * instead of the watch page. It is never a playable stream URL. Recover the
     * video ID from docid and resolve the actual watch page through NewPipe.
     */
    private static String normalizeYouTubePageUrl(String value) {
        try {
            Uri uri = Uri.parse(value == null ? "" : value.trim());
            String host = uri.getHost();
            if (host == null) return null;
            host = host.toLowerCase(Locale.ROOT);
            boolean youtubeHost = host.equals("youtu.be") || host.endsWith(".youtu.be")
                    || host.equals("youtube.com") || host.endsWith(".youtube.com")
                    || host.equals("youtube-nocookie.com") || host.endsWith(".youtube-nocookie.com");
            if (!youtubeHost) return null;

            String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
            if (path.startsWith("/api/stats/")) {
                String docId = uri.getQueryParameter("docid");
                if (docId == null || !docId.matches("[A-Za-z0-9_-]{11}")) return null;
                return "https://www.youtube.com/watch?v=" + docId;
            }

            String videoId = uri.getQueryParameter("v");
            if (videoId == null || videoId.isEmpty()) {
                List<String> segments = uri.getPathSegments();
                if (segments != null && !segments.isEmpty()) {
                    String last = segments.get(segments.size() - 1);
                    if (path.matches("(?i).*/(?:shorts|live|embed|v)/[^/]+/?$")
                            || "youtu.be".equalsIgnoreCase(host)) videoId = last;
                }
            }
            if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) return null;
            return "https://www.youtube.com/watch?v=" + videoId;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isHttp(String value) {
        try {
            Uri uri = Uri.parse(value);
            String scheme = uri.getScheme();
            return uri.getHost() != null && ("http".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme));
        } catch (Exception ignored) { return false; }
    }
}
