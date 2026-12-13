package com.aboezzat.share;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Reads real video Representation heights from a DASH MPD without inventing media URLs. */
public final class DashRepresentationExtractor {
    public static final class Representation {
        public final int height;
        public final long bandwidth;
        public final String label;
        Representation(int height, long bandwidth) {
            this.height = height;
            this.bandwidth = bandwidth;
            this.label = height + "p";
        }
    }

    private DashRepresentationExtractor() {}

    public static List<Representation> extract(String manifestUrl, Map<String, String> headers) {
        HttpURLConnection connection = null;
        InputStream input = null;
        try {
            URI base = new URI(manifestUrl);
            String scheme = base.getScheme();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || base.getHost() == null || base.getUserInfo() != null) return Collections.emptyList();
            connection = (HttpURLConnection) new URL(manifestUrl).openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(7000);
            connection.setReadTimeout(7000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/dash+xml,application/xml,text/xml,*/*");
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    String key = entry.getKey(), value = entry.getValue();
                    if (key == null || value == null || value.isEmpty() || value.length() > 8192
                            || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) continue;
                    String lower = key.toLowerCase(Locale.ROOT);
                    if ("user-agent".equals(lower) || "referer".equals(lower) || "origin".equals(lower)
                            || "cookie".equals(lower) || "accept-language".equals(lower)
                            || "accept".equals(lower)) connection.setRequestProperty(key, value);
                }
            }
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return Collections.emptyList();
            String type = connection.getContentType();
            if (type != null && !(type.toLowerCase(Locale.ROOT).contains("dash+xml")
                    || type.toLowerCase(Locale.ROOT).contains("xml"))) return Collections.emptyList();
            input = connection.getInputStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0, count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > 1024 * 1024) return Collections.emptyList();
                bytes.write(buffer, 0, count);
            }

            XmlPullParser parser = Xml.newPullParser();
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
            parser.setFeature(XmlPullParser.FEATURE_VALIDATION, false);
            parser.setInput(new ByteArrayInputStream(bytes.toByteArray()), "UTF-8");
            boolean videoAdaptation = false;
            Map<Integer, Representation> unique = new LinkedHashMap<>();
            int event;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("AdaptationSet".equals(tag)) {
                        String mime = parser.getAttributeValue(null, "mimeType");
                        String typeValue = parser.getAttributeValue(null, "contentType");
                        videoAdaptation = (mime != null && mime.toLowerCase(Locale.ROOT).startsWith("video"))
                                || "video".equalsIgnoreCase(typeValue);
                    } else if ("Representation".equals(tag)) {
                        String mime = parser.getAttributeValue(null, "mimeType");
                        String contentType = parser.getAttributeValue(null, "contentType");
                        boolean video = videoAdaptation
                                || (mime != null && mime.toLowerCase(Locale.ROOT).startsWith("video"))
                                || "video".equalsIgnoreCase(contentType);
                        if (!video) continue;
                        String heightValue = parser.getAttributeValue(null, "height");
                        String bandwidthValue = parser.getAttributeValue(null, "bandwidth");
                        int height = heightValue == null ? 0 : Integer.parseInt(heightValue);
                        long bandwidth = bandwidthValue == null ? 0L : Long.parseLong(bandwidthValue);
                        if (height >= 144 && height <= 4320) {
                            Representation current = unique.get(height);
                            if (current == null || bandwidth > current.bandwidth) {
                                unique.put(height, new Representation(height, bandwidth));
                            }
                        }
                        if (unique.size() >= 16) break;
                    }
                } else if (event == XmlPullParser.END_TAG && "AdaptationSet".equals(parser.getName())) {
                    videoAdaptation = false;
                }
            }
            List<Representation> result = new ArrayList<>(unique.values());
            result.sort(Comparator.comparingInt((Representation item) -> item.height).reversed());
            return result;
        } catch (Exception ignored) {
            return Collections.emptyList();
        } finally {
            try { if (input != null) input.close(); } catch (Exception ignored) {}
            if (connection != null) connection.disconnect();
        }
    }
}
