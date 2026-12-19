package com.aboezzat.share;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.webkit.MimeTypeMap;

import androidx.core.app.NotificationCompat;

import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Iterator;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLSocket;

import fi.iki.elonen.NanoHTTPD;

public class CastKeepAliveService extends Service {
    private static final String CHANNEL_ID = "aboezzat_cast_background";
    private static final int NOTIFICATION_ID = 8401;
    private static final long REFRESH_INTERVAL_MS = 15000L;
    private static final String PREFS_NAME = "AboEzzatSharePrefs";
    private static final String PREF_MEDIA_URI = "local_server_media_uri";
    private static volatile Uri selectedMediaUri;
    private static volatile String mediaAccessToken = "";
    // Each issued media URL owns an immutable URI/token pair. A later selection
    // must never make an earlier playlist URL point at a different document.
    private static final java.util.LinkedHashMap<String, Uri> MEDIA_ITEMS =
            new java.util.LinkedHashMap<String, Uri>(128, 0.75f, true);
    private static final int MAX_MEDIA_ITEMS = 128;
    private static final SecureRandom MEDIA_TOKEN_RANDOM = new SecureRandom();
    private LocalMediaServer localServer;
    private volatile boolean localServerReady;
    private static volatile boolean sharedServerReady;

    public static boolean isLocalServerReady() { return sharedServerReady; }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshNotification = new Runnable() {
        @Override public void run() {
            updateNotification();
            handler.postDelayed(this, REFRESH_INTERVAL_MS);
        }
    };

    public static void start(Context context) {
        Intent intent = new Intent(context, CastKeepAliveService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static synchronized void setSelectedMediaUri(Context context, Uri uri) {
        selectedMediaUri = uri;
        mediaAccessToken = uri == null ? "" : createMediaAccessToken();
        SharedPreferences.Editor edit = context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS).edit();
        if (uri == null) {
            edit.remove(PREF_MEDIA_URI);
        } else {
            // Keep the legacy "currently selected" key for backward compatibility.
            edit.putString(PREF_MEDIA_URI, uri.toString());
            MEDIA_ITEMS.put(mediaAccessToken, uri);
            while (MEDIA_ITEMS.size() > MAX_MEDIA_ITEMS) {
                String eldest = MEDIA_ITEMS.keySet().iterator().next();
                MEDIA_ITEMS.remove(eldest);
            }
            org.json.JSONArray savedItems = new org.json.JSONArray();
            for (java.util.Map.Entry<String, Uri> item : MEDIA_ITEMS.entrySet()) {
                org.json.JSONObject row = new org.json.JSONObject();
                try {
                    row.put("token", item.getKey());
                    row.put("uri", item.getValue().toString());
                    savedItems.put(row);
                } catch (org.json.JSONException ignored) { }
            }
            edit.putString("local_media_items_v1", savedItems.toString());
        }
        edit.apply();
    }

    private static synchronized Uri findMediaUri(String token) {
        if (token == null || token.length() != 43) return null;
        return MEDIA_ITEMS.get(token);
    }

    public static String getMediaAccessToken() {
        return mediaAccessToken;
    }

    private static String createMediaAccessToken() {
        byte[] token = new byte[32];
        MEDIA_TOKEN_RANDOM.nextBytes(token);
        return android.util.Base64.encodeToString(token,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP
                        | android.util.Base64.NO_PADDING);
    }

    private static boolean isValidMediaToken(String supplied) {
        if (supplied == null || supplied.length() != 43
                || !supplied.matches("[A-Za-z0-9_-]{43}")) return false;
        return findMediaUri(supplied) != null;
    }

    @Override public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        String saved = getSharedPreferences(PREFS_NAME, MODE_PRIVATE | MODE_MULTI_PROCESS)
                .getString(PREF_MEDIA_URI, null);
        SharedPreferences mediaPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE | MODE_MULTI_PROCESS);
        try {
            org.json.JSONArray savedItems = new org.json.JSONArray(
                    mediaPrefs.getString("local_media_items_v1", "[]"));
            for (int i = 0; i < savedItems.length(); i++) {
                org.json.JSONObject row = savedItems.optJSONObject(i);
                if (row == null) continue;
                String token = row.optString("token", "");
                String uri = row.optString("uri", "");
                if (token.matches("[A-Za-z0-9_-]{43}") && !uri.isEmpty()) {
                    MEDIA_ITEMS.put(token, Uri.parse(uri));
                }
            }
        } catch (Exception ignored) { }
        if (saved != null) {
            try {
                selectedMediaUri = Uri.parse(saved);
                mediaAccessToken = createMediaAccessToken();
                MEDIA_ITEMS.put(mediaAccessToken, selectedMediaUri);
            } catch (Exception ignored) {
                selectedMediaUri = null;
                mediaAccessToken = "";
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        startLocalServer();
        handler.removeCallbacks(refreshNotification);
        handler.postDelayed(refreshNotification, REFRESH_INTERVAL_MS);
        return START_STICKY;
    }

    private void startLocalServer() {
        if (localServer != null) return;
        try {
            localServer = new LocalMediaServer(8088);
            // TLS-only listener: do not expose plaintext HTTP if identity setup fails.
            localServer.makeSecure(CastTlsIdentity.getServerSocketFactory(),
                    new String[]{"TLSv1.2"});
            localServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            localServerReady = true;
            sharedServerReady = true;
        } catch (Exception e) {
            DownloadDiagnostics.recordFailure(this, "تشغيل خادم الوسائط في الخلفية", e, "فشل بدء خادم الوسائط أو خادم المشاركة الداخلية.");
            localServerReady = false;
            sharedServerReady = false;
            android.util.Log.e("AboEzzatCast", "Could not start background media server", e);
            if (localServer != null) {
                try { localServer.stop(); } catch (Exception ignored) {}
                localServer = null;
            }
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "تشغيل AboEzzat Cast في الخلفية",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("إشعار مستمر يوضح حالة AboEzzat Cast وخدماته");
        channel.setShowBadge(false);
        channel.setSound(null, null);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent launchIntent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent contentIntent = launchIntent == null ? null : PendingIntent.getActivity(
                this, 8402, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String accessibility = isAccessibilityEnabled()
                ? "إمكانية الوصول تعمل" : "إمكانية الوصول متوقفة";
        String server = localServerReady ? "بث الوسائط جاهز" : "خادم بث الوسائط غير جاهز";
        String vpn = isVpnActive() ? " • VPN متصل" : "";
        String status = "التطبيق يعمل في الخلفية • " + accessibility
                + " • " + server + vpn;

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("AboEzzat Cast")
                .setContentText(status)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(status))
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true);
        if (contentIntent != null) builder.setContentIntent(contentIntent);
        return builder.build();
    }

    private void updateNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
    }

    private boolean isAccessibilityEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || enabled.isEmpty()) return false;
        String target = new ComponentName(this,
                ClipboardShortcutAccessibilityService.class).flattenToString();
        for (String item : enabled.split(":")) {
            if (target.equalsIgnoreCase(item.trim())) return true;
        }
        return false;
    }

    private boolean isVpnActive() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
        ConnectivityManager connectivity =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivity == null) return false;
        Network network = connectivity.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
        return capabilities != null
                && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private String getMediaDisplayName(Uri uri) {
        if (uri == null) return null;
        String name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) return null;
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    private long queryMediaLength(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri,
                    new String[]{OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (column >= 0 && !cursor.isNull(column)) return cursor.getLong(column);
            }
        } catch (Exception e) {
            android.util.Log.w("AboEzzatCast", "Could not query local media size", e);
        } finally {
            if (cursor != null) cursor.close();
        }
        return -1L;
    }



    private void recordLocalTransferBytes(long count) {
        if (count <= 0L) return;
        SharedPreferences usage = getSharedPreferences(PREFS_NAME, MODE_PRIVATE | MODE_MULTI_PROCESS);
        java.text.SimpleDateFormat dayFormat = new java.text.SimpleDateFormat("yyyyMMdd", Locale.US);
        java.text.SimpleDateFormat monthFormat = new java.text.SimpleDateFormat("yyyyMM", Locale.US);
        String day = dayFormat.format(new java.util.Date());
        String month = monthFormat.format(new java.util.Date());
        synchronized (CastKeepAliveService.class) {
            long total = usage.getLong("usage_local_transfer_total", 0L) + count;
            long today = usage.getString("usage_local_transfer_day", "").equals(day)
                    ? usage.getLong("usage_local_transfer_today", 0L) : 0L;
            long monthly = usage.getString("usage_local_transfer_month_key", "").equals(month)
                    ? usage.getLong("usage_local_transfer_month", 0L) : 0L;
            usage.edit().putLong("usage_local_transfer_total", total)
                    .putLong("usage_local_transfer_today", today + count)
                    .putLong("usage_local_transfer_month", monthly + count)
                    .putString("usage_local_transfer_day", day)
                    .putString("usage_local_transfer_month_key", month).apply();
        }
    }


    private class LocalMediaServer extends NanoHTTPD {
        LocalMediaServer(int port) { super(port); }

    private String decryptPairedReceiverSecret(String encrypted) {
        if (encrypted == null || encrypted.isEmpty()) return "";
        try {
            byte[] packedBytes = android.util.Base64.decode(encrypted, android.util.Base64.NO_WRAP);
            ByteBuffer packed = ByteBuffer.wrap(packedBytes);
            int ivLength = packed.getInt();
            if (ivLength < 12 || ivLength > 16 || packed.remaining() <= ivLength) return "";
            byte[] iv = new byte[ivLength];
            packed.get(iv);
            byte[] ciphertext = new byte[packed.remaining()];
            packed.get(ciphertext);
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            SecretKey key = ((KeyStore.SecretKeyEntry)store.getEntry(
                    "AboEzzatCast.ReceiverAuthKey", null)).getSecretKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception error) {
            android.util.Log.w("AboEzzatCast", "Could not decrypt paired Receiver key");
            return "";
        }
    }

    private boolean verifyIncomingShareRequest(IHTTPSession session, String path, byte[] body) {
        try {
            Map<String, String> headers = session.getHeaders();
            String clientId = headers.get("x-aboezzat-client");
            String expectedClientId = getSharedPreferences(PREFS_NAME,
                    Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS).getString("receiver_client_id", "");
            if (clientId == null || !clientId.equals(expectedClientId)
                    || !clientId.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-5][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}"))
                return false;
            String remoteIp = session.getRemoteIpAddress();
            java.net.InetAddress remote = java.net.InetAddress.getByName(remoteIp);
            if (!(remote instanceof java.net.Inet4Address) || !remote.isSiteLocalAddress()
                    || remote.isLoopbackAddress() || remote.isLinkLocalAddress()
                    || remote.isMulticastAddress()) return false;
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME,
                    Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
            String secret = decryptPairedReceiverSecret(prefs.getString("receiver_auth_secret_" + remoteIp, ""));
            if (secret.length() < 40) return false;
            String timestamp = headers.get("x-aboezzat-time");
            String nonce = headers.get("x-aboezzat-nonce");
            String supplied = headers.get("x-aboezzat-signature");
            if (timestamp == null || nonce == null || supplied == null
                    || nonce.length() < 16 || nonce.length() > 80 || supplied.length() > 128) return false;
            long requestTime = Long.parseLong(timestamp);
            long now = System.currentTimeMillis();
            if (requestTime < now - 90000L || requestTime > now + 90000L) return false;
            String bodyHash = android.util.Base64.encodeToString(
                    java.security.MessageDigest.getInstance("SHA-256").digest(body),
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
            String canonical = "POST\n" + path + "\n" + bodyHash + "\n" + timestamp
                    + "\n" + nonce + "\n" + clientId;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = android.util.Base64.encodeToString(
                    mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)),
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
            if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                    supplied.getBytes(StandardCharsets.US_ASCII))) return false;

            SharedPreferences replay = getSharedPreferences("AboEzzatCastShareReplay", MODE_PRIVATE);
            org.json.JSONObject recent = new org.json.JSONObject(replay.getString("nonces", "{}"));
            Iterator<String> keys = recent.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                long seen = recent.optLong(key, 0L);
                if (seen <= 0L || now - seen > 120000L) keys.remove();
            }
            if (recent.has(nonce) || recent.length() >= 4096) return false;
            recent.put(nonce, now);
            return replay.edit().putString("nonces", recent.toString()).commit();
        } catch (Exception error) {
            android.util.Log.w("AboEzzatCast", "Rejected internal share authentication", error);
            return false;
        }
    }

    private Response handleIncomingShare(IHTTPSession session, String path) {
        if (session.getMethod() != Method.POST)
            return newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "application/json",
                    "{\"ok\":false,\"error\":\"POST required\"}");
        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);
            String rawBody = files.get("postData");
            if (rawBody == null || rawBody.length() == 0 || rawBody.length() > 60000)
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                        "{\"ok\":false,\"error\":\"Invalid body\"}");
            byte[] body = rawBody.getBytes(StandardCharsets.UTF_8);
            if (!verifyIncomingShareRequest(session, path, body))
                return newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json",
                        "{\"ok\":false,\"error\":\"Unauthorized\"}");
            org.json.JSONObject payload = new org.json.JSONObject(rawBody);
            if ("/share/chunk".equals(path)) {
                byte[] chunk = android.util.Base64.decode(payload.getString("data"),
                        android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
                CastInternalShareStore.acceptChunk(CastKeepAliveService.this, payload.getString("transfer"),
                        payload.getString("name"), payload.getInt("index"), payload.getInt("total"),
                        payload.getLong("size"), payload.getString("sha256"), chunk);
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                        new org.json.JSONObject().put("ok", true).put("index", payload.getInt("index")).toString());
            }
            org.json.JSONObject result = CastInternalShareStore.finish(CastKeepAliveService.this, payload.getString("transfer"));
            return newFixedLengthResponse(Response.Status.OK, "application/json", result.toString());
        } catch (Exception error) {
            android.util.Log.w("AboEzzatCast", "Internal share receive failed", error);
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                    "{\"ok\":false,\"error\":\"Transfer rejected or incomplete\"}");
        }
    }

    /**
     * Observe the first read from each accepted TLS socket. In NanoHTTPD 2.3.1,
     * the TLS handshake is triggered by the first socket read, before serve()
     * is called, so logging inside serve() cannot diagnose handshake failures.
     * Never log request bytes, URLs, query parameters, or media access tokens.
     */
    @Override
    protected ClientHandler createClientHandler(final Socket acceptedSocket, final InputStream inputStream) {
        if (!(acceptedSocket instanceof SSLSocket)) {
            return super.createClientHandler(acceptedSocket, inputStream);
        }

        final SSLSocket tlsSocket = (SSLSocket) acceptedSocket;
        final String peerAddress = acceptedSocket.getInetAddress() == null
                ? "unknown" : acceptedSocket.getInetAddress().getHostAddress();
        final AtomicBoolean handshakeOutcomeLogged = new AtomicBoolean(false);

        InputStream monitoredInput = new FilterInputStream(inputStream) {
            private void logHandshakeSuccess() {
                if (!handshakeOutcomeLogged.compareAndSet(false, true)) return;
                try {
                    javax.net.ssl.SSLSession session = tlsSocket.getSession();
                    android.util.Log.i("AboEzzatCast",
                            "Media TLS handshake succeeded: peer=" + peerAddress
                                    + " protocol=" + session.getProtocol()
                                    + " cipher=" + session.getCipherSuite());
                } catch (Exception diagnosticError) {
                    android.util.Log.i("AboEzzatCast",
                            "Media TLS handshake succeeded: peer=" + peerAddress
                                    + " session_details=unavailable");
                }
            }

            private void logHandshakeFailure(IOException error) {
                if (!handshakeOutcomeLogged.compareAndSet(false, true)) return;
                Throwable cause = error.getCause();
                String detail = error.getClass().getSimpleName();
                if (cause != null) detail += "/" + cause.getClass().getSimpleName();
                android.util.Log.w("AboEzzatCast",
                        "Media TLS handshake/read failed before HTTP request: peer="
                                + peerAddress + " error=" + detail);
            }

            @Override
            public int read() throws IOException {
                try {
                    int value = super.read();
                    if (value >= 0) logHandshakeSuccess();
                    return value;
                } catch (IOException error) {
                    logHandshakeFailure(error);
                    throw error;
                }
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                try {
                    int count = super.read(buffer, offset, length);
                    if (count > 0) logHandshakeSuccess();
                    return count;
                } catch (IOException error) {
                    logHandshakeFailure(error);
                    throw error;
                }
            }
        };

        return new ClientHandler(monitoredInput, acceptedSocket);
    }

        private String guessMediaMimeType(String name) {
            if (name == null) return null;
            String clean = name.trim();
            int query = clean.indexOf('?');
            if (query >= 0) clean = clean.substring(0, query);
            int slash = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\'));
            if (slash >= 0) clean = clean.substring(slash + 1);
            int dot = clean.lastIndexOf('.');
            if (dot < 0 || dot == clean.length() - 1) return null;
            String extension = clean.substring(dot + 1).toLowerCase(Locale.ROOT);
            if ("m4v".equals(extension) || "m4".equals(extension)) return "video/mp4";
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        }

        @Override public Response serve(IHTTPSession session) {
            String requestPath = session.getUri();
            if ("/share/chunk".equals(requestPath) || "/share/finish".equals(requestPath)) {
                return handleIncomingShare(session, requestPath);
            }
            if (requestPath == null || !requestPath.toLowerCase(Locale.ROOT)
                    .matches("/media\\.(jpg|mp4|m4v|mkv|webm|mov|avi|flv|mpg|mpeg|3gp|ogv|wmv|vob|ts|m2ts|mp3|m4a|aac|ogg|oga|opus|wav|flac|mid|midi)")) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found");
            }
            String suppliedToken = session.getParms().get("token");
            if (!isValidMediaToken(suppliedToken)) {
                Response denied = newFixedLengthResponse(Response.Status.FORBIDDEN,
                        "text/plain", "Access denied");
                denied.addHeader("Cache-Control", "no-store, max-age=0");
                denied.addHeader("Pragma", "no-cache");
                denied.addHeader("X-Content-Type-Options", "nosniff");
                return denied;
            }
            final Uri mediaUri = findMediaUri(suppliedToken);
            if (mediaUri == null) return newFixedLengthResponse(Response.Status.NOT_FOUND,
                    "text/plain", "Media token expired or unknown");

            AssetFileDescriptor afd = null;
            try {
                afd = getContentResolver().openAssetFileDescriptor(mediaUri, "r");
                if (afd == null) return newFixedLengthResponse(Response.Status.NOT_FOUND,
                        "text/plain", "Media file unavailable");

                long fileLength = afd.getLength();
                if (fileLength < 0) fileLength = queryMediaLength(mediaUri);

                String mime = getContentResolver().getType(mediaUri);
                String displayName = getMediaDisplayName(mediaUri);
                if (mime == null || mime.trim().isEmpty()
                        || "application/octet-stream".equalsIgnoreCase(mime)) {
                    String guessed = guessMediaMimeType(displayName);
                    if (guessed == null) guessed = guessMediaMimeType(mediaUri.getLastPathSegment());
                    // The Cast URL route is the final MIME hint. In particular,
                    // unknown SAF providers are routed as /media.mp4; returning
                    // application/octet-stream here makes DLNA MIME checks reject it.
                    if (guessed == null) guessed = guessMediaMimeType(requestPath);
                    if (guessed != null) mime = guessed;
                }
                // Android providers disagree on the legacy M4V MIME label. DLNA
                // controllers commonly recognize it as MP4, so advertise the
                // standardized MP4 media type for this compatible container.
                if ("video/x-m4v".equalsIgnoreCase(mime)
                        || "video/m4v".equalsIgnoreCase(mime)) mime = "video/mp4";
                if (mime == null || mime.trim().isEmpty()) mime = "application/octet-stream";

                // Some SAF/cloud document providers expose a readable stream but report
                // UNKNOWN_LENGTH. Do not reject those files: stream them chunked. When
                // Media3 requests a byte range, a 200 response from byte zero is valid;
                // Media3 performs the requested skip itself.
                if (fileLength < 0L) {
                    final AssetFileDescriptor responseAfd = afd;
                    FileInputStream rawStream = afd.createInputStream();
                    java.io.InputStream stream = new java.io.FilterInputStream(rawStream) {
                        @Override public int read() throws IOException {
                            int value = super.read();
                            if (value >= 0) recordLocalTransferBytes(1L);
                            return value;
                        }
                        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                            int count = super.read(buffer, offset, length);
                            if (count > 0) recordLocalTransferBytes(count);
                            return count;
                        }
                        @Override public void close() throws IOException {
                            try { super.close(); }
                            finally { try { responseAfd.close(); } catch (IOException ignored) {} }
                        }
                    };
                    Response response = newChunkedResponse(Response.Status.OK, mime, stream);
                    response.addHeader("Cache-Control", "no-store, max-age=0");
                    response.addHeader("Pragma", "no-cache");
                    response.addHeader("X-Content-Type-Options", "nosniff");
                    return response;
                }
                if (fileLength == 0L) {
                    afd.close();
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                            "text/plain", "Selected media is empty");
                }

                long start = 0L, end = fileLength - 1L;
                boolean partial = false;
                String range = session.getHeaders().get("range");
                if (range != null && !range.trim().isEmpty()) {
                    try {
                        if (!range.startsWith("bytes=")) throw new IllegalArgumentException("Unsupported range");
                        String spec = range.substring(6).trim();
                        int comma = spec.indexOf(',');
                        if (comma >= 0) spec = spec.substring(0, comma).trim();
                        int dash = spec.indexOf('-');
                        if (dash < 0) throw new IllegalArgumentException("Malformed range");
                        String left = spec.substring(0, dash).trim();
                        String right = spec.substring(dash + 1).trim();
                        if (left.isEmpty()) {
                            long suffix = Long.parseLong(right);
                            if (suffix <= 0) throw new IllegalArgumentException("Invalid suffix range");
                            start = Math.max(0L, fileLength - suffix);
                            end = fileLength - 1L;
                        } else {
                            start = Long.parseLong(left);
                            end = right.isEmpty() ? fileLength - 1L : Long.parseLong(right);
                        }
                        if (start < 0 || start >= fileLength || end < start)
                            throw new IllegalArgumentException("Range outside file");
                        end = Math.min(end, fileLength - 1L);
                        partial = true;
                    } catch (Exception invalidRange) {
                        try { afd.close(); } catch (IOException ignored) {}
                        Response response = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE,
                                "text/plain", "");
                        response.addHeader("Content-Range", "bytes */" + fileLength);
                        response.addHeader("Accept-Ranges", "bytes");
                        return response;
                    }
                }

                long contentLength = end - start + 1L;
                final AssetFileDescriptor responseAfd = afd;
                FileInputStream rawStream = afd.createInputStream();
                java.io.InputStream stream = new java.io.FilterInputStream(rawStream) {
                    @Override public int read() throws IOException {
                        int value = super.read();
                        if (value >= 0) recordLocalTransferBytes(1L);
                        return value;
                    }
                    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                        int count = super.read(buffer, offset, length);
                        if (count > 0) recordLocalTransferBytes(count);
                        return count;
                    }
                    @Override public void close() throws IOException {
                        try { super.close(); }
                        finally { try { responseAfd.close(); } catch (IOException ignored) {} }
                    }
                };
                long toSkip = start;
                while (toSkip > 0) {
                    long skipped = stream.skip(toSkip);
                    if (skipped <= 0) {
                        if (stream.read() == -1) throw new IOException("Cannot seek to requested range");
                        skipped = 1;
                    }
                    toSkip -= skipped;
                }

                Response response = newFixedLengthResponse(
                        partial ? Response.Status.PARTIAL_CONTENT : Response.Status.OK,
                        mime, stream, contentLength);
                response.addHeader("Content-Length", String.valueOf(contentLength));
                response.addHeader("Accept-Ranges", "bytes");
                response.addHeader("Cache-Control", "no-store, max-age=0");
                response.addHeader("Pragma", "no-cache");
                response.addHeader("X-Content-Type-Options", "nosniff");
                if (partial) response.addHeader("Content-Range",
                        "bytes " + start + "-" + end + "/" + fileLength);
                return response;
            } catch (Exception e) {
                if (afd != null) {
                    try { afd.close(); } catch (IOException ignored) {}
                }
                DownloadDiagnostics.recordFailure(CastKeepAliveService.this, "تقديم ملف وسائط محلي للريسيفر", e, "فشل قراءة أو إرسال نطاق من ملف الوسائط المحلي.");
                android.util.Log.e("AboEzzatCast", "Failed to serve local media", e);
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain",
                        "Error loading local media");
            }
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Keep the user-visible foreground session alive when the launcher task is swiped away.
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(refreshNotification);
        if (localServer != null) {
            try { localServer.stop(); } catch (Exception ignored) {}
            localServer = null;
        }
        localServerReady = false;
        sharedServerReady = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
