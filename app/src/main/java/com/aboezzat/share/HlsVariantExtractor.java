package com.aboezzat.share;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads an HLS master playlist and returns its real, advertised video renditions. */
public final class HlsVariantExtractor {
    public static final class Variant {
        public final String url;
        public final String label;
        public final int height;
        public final String audioUrl;
        Variant(String url, String label, int height, String audioUrl) {
            this.url = url;
            this.label = label;
            this.height = height;
            this.audioUrl = audioUrl;
        }
    }

    private static final Pattern RESOLUTION =
            Pattern.compile("(?i)RESOLUTION\\s*=\\s*\\d+x(\\d+)");
    private static final Pattern BANDWIDTH =
            Pattern.compile("(?i)BANDWIDTH\\s*=\\s*(\\d+)");
    private static final Pattern AUDIO_GROUP = Pattern.compile("(?i)(?:^|,)\\s*AUDIO\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern GROUP_ID = Pattern.compile("(?i)(?:^|,)\\s*GROUP-ID\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern MEDIA_URI = Pattern.compile("(?i)(?:^|,)\\s*URI\\s*=\\s*\"([^\"]+)\"");
    private HlsVariantExtractor() {}

    public static List<Variant> extract(String manifestUrl, Map<String, String> headers) {
        HttpURLConnection connection = null;
        InputStream input = null;
        try {
            URI base = new URI(manifestUrl);
            if (!isPublicHttp(base)) return Collections.emptyList();
            final String originalHost = base.getHost();
            final boolean originalHttps = "https".equalsIgnoreCase(base.getScheme());

            // Some HLS providers redirect a signed master playlist to a CDN.
            // Follow a small, validated redirect chain instead of treating the
            // initial 302/307 as an unplayable manifest.
            int status = -1;
            for (int redirect = 0; redirect <= 5; redirect++) {
                if (!isPublicHttp(base)) return Collections.emptyList();
                connection = (HttpURLConnection) new URL(base.toString()).openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(7000);
                connection.setReadTimeout(7000);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,*/*");
                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        String key = entry.getKey();
                        String value = entry.getValue();
                        if (key == null || value == null || value.isEmpty() || value.length() > 8192
                                || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) continue;
                        String lower = key.toLowerCase(Locale.ROOT);
                        if ("user-agent".equals(lower) || "referer".equals(lower) || "origin".equals(lower)
                                || ("cookie".equals(lower) && originalHost.equalsIgnoreCase(base.getHost()))
                                || "accept-language".equals(lower) || "accept".equals(lower)) {
                            connection.setRequestProperty(key, value);
                        }
                    }
                }
                status = connection.getResponseCode();
                if (status == HttpURLConnection.HTTP_MOVED_PERM
                        || status == HttpURLConnection.HTTP_MOVED_TEMP
                        || status == HttpURLConnection.HTTP_SEE_OTHER
                        || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    connection.disconnect();
                    connection = null;
                    if (location == null || redirect == 5) return Collections.emptyList();
                    URI next = base.resolve(location);
                    if (!isPublicHttp(next) || (originalHttps && !"https".equalsIgnoreCase(next.getScheme()))) {
                        return Collections.emptyList();
                    }
                    base = next;
                    continue;
                }
                break;
            }
            if (status != HttpURLConnection.HTTP_OK || connection == null) return Collections.emptyList();
            String type = connection.getContentType();
            if (type != null && !(type.toLowerCase(Locale.ROOT).contains("mpegurl")
                    || type.toLowerCase(Locale.ROOT).contains("vnd.apple"))) return Collections.emptyList();
            input = connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0, read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > 1024 * 1024) return Collections.emptyList();
                output.write(buffer, 0, read);
            }
            String body = output.toString("UTF-8");
            if (!body.startsWith("#EXTM3U") || !body.contains("#EXT-X-STREAM-INF")) return Collections.emptyList();

            Map<String, String> audioGroups = new LinkedHashMap<>();
            for (String raw : body.split("\\r?\\n")) {
                String line = raw.trim();
                if (!line.startsWith("#EXT-X-MEDIA:") || !line.toUpperCase(Locale.ROOT).contains("TYPE=AUDIO")) continue;
                String attrs = line.substring("#EXT-X-MEDIA:".length());
                Matcher group = GROUP_ID.matcher(attrs);
                Matcher mediaUri = MEDIA_URI.matcher(attrs);
                if (group.find() && mediaUri.find()) {
                    try {
                        URI resolvedAudio = base.resolve(mediaUri.group(1));
                        if (isHttp(resolvedAudio) && resolvedAudio.getHost() != null && resolvedAudio.getUserInfo() == null) {
                            audioGroups.put(group.group(1), resolvedAudio.toString());
                        }
                    } catch (Exception ignored) {}
                }
            }
            Map<String, Variant> unique = new LinkedHashMap<>();
            String pendingInfo = null;
            for (String raw : body.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    pendingInfo = line.substring("#EXT-X-STREAM-INF:".length());
                    continue;
                }
                if (pendingInfo == null || line.isEmpty() || line.startsWith("#")) continue;
                try {
                    URI resolved = base.resolve(line);
                    if (!isHttp(resolved) || resolved.getHost() == null || resolved.getUserInfo() != null) {
                        pendingInfo = null;
                        continue;
                    }
                    String variantUrl = resolved.toString();
                    Matcher resolution = RESOLUTION.matcher(pendingInfo);
                    int height = resolution.find() ? Integer.parseInt(resolution.group(1)) : 0;
                    Matcher bandwidth = BANDWIDTH.matcher(pendingInfo);
                    long bits = bandwidth.find() ? Long.parseLong(bandwidth.group(1)) : 0L;
                    Matcher audioGroup = AUDIO_GROUP.matcher(pendingInfo);
                    String audioUrl = audioGroup.find() ? audioGroups.get(audioGroup.group(1)) : null;
                    String label = height > 0 ? height + "p"
                            : bits > 0 ? String.format(Locale.US, "%.1f Mbps", bits / 1000000.0)
                            : "جودة HLS";
                    if (!unique.containsKey(variantUrl)) unique.put(variantUrl,
                            new Variant(variantUrl, label, height, audioUrl));
                } catch (Exception ignored) {}
                pendingInfo = null;
                if (unique.size() >= 16) break;
            }
            List<Variant> result = new ArrayList<>(unique.values());
            result.sort(Comparator.comparingInt((Variant v) -> v.height).reversed());
            return result;
        } catch (Exception ignored) {
            return Collections.emptyList();
        } finally {
            try { if (input != null) input.close(); } catch (Exception ignored) {}
            if (connection != null) connection.disconnect();
        }
    }

    private static boolean isHttp(URI uri) {
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static boolean isPublicHttp(URI uri) {
        if (uri == null || !isHttp(uri) || uri.getHost() == null || uri.getUserInfo() != null) return false;
        try {
            InetAddress[] addresses = InetAddress.getAllByName(uri.getHost());
            if (addresses == null || addresses.length == 0) return false;
            for (InetAddress address : addresses) {
                if (address.isAnyLocalAddress() || address.isLoopbackAddress()
                        || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                        || address.isMulticastAddress()) return false;
                byte[] bytes = address.getAddress();
                if (bytes.length == 4) {
                    int a = bytes[0] & 255, b = bytes[1] & 255;
                    if (a == 0 || a == 10 || a == 127 || a >= 224
                            || (a == 100 && b >= 64 && b <= 127)
                            || (a == 169 && b == 254)
                            || (a == 172 && b >= 16 && b <= 31)
                            || (a == 192 && (b == 0 || b == 168))
                            || (a == 198 && (b == 18 || b == 19))) return false;
                } else if (bytes.length == 16
                        && (((bytes[0] & 0xfe) == 0xfc)
                        || ((bytes[0] & 255) == 0xfe && (bytes[1] & 0xc0) == 0x80))) {
                    return false;
                }
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
