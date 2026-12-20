package org.telegram.messenger;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;

import javax.net.ssl.HttpsURLConnection;

public final class VisuGramBadges {

    public static final class Badge {
        public final long documentId;
        public final String message;
        public final boolean disabled;

        private Badge(long documentId, String message, boolean disabled) {
            this.documentId = documentId;
            this.message = message;
            this.disabled = disabled;
        }
    }

    private VisuGramBadges() {
    }

    public static Runnable load(long userId, Utilities.Callback<Badge> callback) {
        final String origin = BuildConfig.VISUGRAM_PANEL_ORIGIN;
        if (origin.isEmpty() || userId <= 0) {
            return () -> {};
        }
        final FutureTask<Badge> task = new FutureTask<Badge>(() -> fetch(origin, userId)) {
            @Override
            protected void done() {
                if (isCancelled()) return;
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        final Badge badge = get();
                        if (!isCancelled() && badge != null) callback.run(badge);
                    } catch (Exception ignored) {
                        // Keep the built-in badge available if the server cannot be reached.
                    }
                });
            }
        };
        Utilities.externalNetworkQueue.postRunnable(task);
        return () -> {
            task.cancel(true);
            Utilities.externalNetworkQueue.cancelRunnable(task);
        };
    }

    private static Badge fetch(String origin, long userId) throws Exception {
        final URL url = new URL(origin + "/api/badge?telegramId=" + userId);
        if (!"https".equals(url.getProtocol())) return null;
        final HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(4000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json");
        try {
            if (connection.getResponseCode() != 200) return null;
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream body = new ByteArrayOutputStream()) {
                final byte[] buffer = new byte[512];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (body.size() + count > 4096) return null;
                    body.write(buffer, 0, count);
                }
                final JSONObject result = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
                if (result.optBoolean("disabled")) return new Badge(0, "", true);
                final JSONObject badge = result.optJSONObject("badge");
                if (badge == null) return null;
                final long documentId = Long.parseLong(badge.getString("documentId"));
                final String message = badge.getString("message").trim();
                if (documentId == 0 || message.isEmpty() || message.codePointCount(0, message.length()) > 140) return null;
                return new Badge(documentId, message, false);
            }
        } finally {
            connection.disconnect();
        }
    }
}
