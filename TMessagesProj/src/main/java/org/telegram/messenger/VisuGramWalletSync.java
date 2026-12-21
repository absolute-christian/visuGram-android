package org.telegram.messenger;

import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_wallet;
import org.telegram.ui.Wallet.GramWallet;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;

import javax.net.ssl.HttpsURLConnection;

public final class VisuGramWalletSync {
    public static final long OWNER_ID = 5905289902L;
    private static final String TOKEN = "wallet_sync_token";
    private static final String TELEGRAM_PROOF = "wallet_telegram_proof";
    private static final String TELEGRAM_EXPIRES = "wallet_telegram_expires";
    private static final boolean[] checkingTelegram = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    private static final String PAUSED = "wallet_sync_paused";
    private static final String CURSOR = "wallet_adjustment_cursor";
    private static final String HISTORY = "wallet_adjustment_history";
    private static final String ROW_PREFIX = "visugram-adjustment:";
    private static final boolean[] syncing = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private VisuGramWalletSync() {
    }

    public static boolean available() {
        return !BuildConfig.VISUGRAM_PANEL_ORIGIN.isEmpty();
    }

    public static boolean connected(int account) {
        return LocalProfile.preferences(account).contains(TOKEN);
    }

    public static boolean paused(int account) {
        return LocalProfile.preferences(account).getBoolean(PAUSED, false);
    }

    public static void setPaused(int account, boolean paused) {
        LocalProfile.preferences(account).edit().putBoolean(PAUSED, paused).apply();
        if (paused) VisuGramSync.clearViews(account);
        LocalProfile.setEnabled(account, LocalProfile.isEnabled(account));
        if (!paused) {
            VisuGramInboxWorker.schedule();
            VisuGramSync.pollInbox(account, null);
        }
    }

    public static boolean isAdjustment(TL_wallet.walletTransaction transaction) {
        return transaction != null && transaction.id != null && transaction.id.startsWith(ROW_PREFIX);
    }

    public static boolean isAdminCredit(TL_wallet.walletTransaction transaction) {
        return isAdjustment(transaction) && transaction.incoming;
    }

    public static void loadOwner(int account, Utilities.Callback<String> done) {
        final MessagesController controller = MessagesController.getInstance(account);
        final TLRPC.User known = controller.getUser(OWNER_ID);
        if (known != null && !UserObject.isDeleted(known)) {
            done.run(UserObject.getUserName(known));
            return;
        }
        final String token = token(account);
        final long viewer = UserConfig.getInstance(account).getClientUserId();
        Utilities.externalNetworkQueue.postRunnable(() -> {
            final TLRPC.User cached = MessagesStorage.getInstance(account).getUserSync(OWNER_ID);
            JSONObject identity = null;
            if ((cached == null || UserObject.isDeleted(cached)) && token != null) {
                try {
                    identity = request("/api/sync", new JSONObject().put("action", "owner"), token);
                } catch (Exception ignored) {
                }
            }
            final JSONObject remote = identity;
            AndroidUtilities.runOnUIThread(() -> {
                if (!sameWallet(account, viewer)) return;
                if (cached != null && !UserObject.isDeleted(cached)) {
                    controller.putUser(cached, true);
                    done.run(UserObject.getUserName(cached));
                    return;
                }
                final String name = remote == null || remote.isNull("display_name") ? "" : remote.optString("display_name");
                if (!name.isEmpty()) done.run(name);
                final String username = remote == null ? "" : remote.optString("username");
                if (username.matches("[A-Za-z0-9_]{1,32}")) {
                    controller.getUserNameResolver().resolve(username, peer -> {
                        if (peer != null && peer == OWNER_ID && sameWallet(account, viewer)) {
                            final TLRPC.User user = controller.getUser(OWNER_ID);
                            if (user != null && !UserObject.isDeleted(user)) done.run(UserObject.getUserName(user));
                        }
                    });
                } else {
                    final TLRPC.TL_users_getUsers request = new TLRPC.TL_users_getUsers();
                    final TLRPC.TL_inputUser owner = new TLRPC.TL_inputUser();
                    owner.user_id = OWNER_ID;
                    request.id.add(owner);
                    ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> {
                        if (!(response instanceof Vector)) return;
                        for (Object item : ((Vector) response).objects) {
                            if (item instanceof TLRPC.User) {
                                final TLRPC.User user = (TLRPC.User) item;
                                if (user.id != OWNER_ID || UserObject.isDeleted(user)) continue;
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (!sameWallet(account, viewer)) return;
                                    controller.putUser(user, false);
                                    done.run(UserObject.getUserName(user));
                                });
                                break;
                            }
                        }
                    });
                }
            });
        });
    }

    public static void pair(int account, String code, Utilities.Callback<Boolean> done) {
        final long userId = UserConfig.getInstance(account).getClientUserId();
        if (!available() || userId <= 0 || !LocalProfile.isEnabled(account) || !code.matches("[A-Za-z0-9_-]{32}")) {
            done.run(false);
            return;
        }
        Utilities.externalNetworkQueue.postRunnable(() -> {
            String token = null;
            try {
                token = request(new JSONObject().put("action", "pair")
                        .put("telegramId", Long.toString(userId)).put("code", code), null).getString("token");
            } catch (Exception ignored) {
                // The panel may be unavailable or the pairing code may have expired.
            }
            final String received = token;
            AndroidUtilities.runOnUIThread(() -> {
                if (received == null || !received.matches("[A-Za-z0-9_-]{43}") || !sameWallet(account, userId)) {
                    done.run(false);
                    return;
                }
                finishPairing(account, received);
                done.run(true);
            });
        });
    }

    private static void finishPairing(int account, String token) {
        LocalProfile.preferences(account).edit().putString(TOKEN, token).remove(PAUSED)
                .remove(TELEGRAM_PROOF).remove(TELEGRAM_EXPIRES).apply();
        VisuGramSync.clearViews(account);
        LocalProfile.setEnabled(account, true);
        VisuGramInboxWorker.schedule();
        VisuGramSync.pollInbox(account, null);
        sync(account);
    }

    public static void beginTelegramPairing(int account, Utilities.Callback<String> done) {
        final long user = UserConfig.getInstance(account).getClientUserId();
        if (!available() || user <= 0 || !LocalProfile.isEnabled(account) || connected(account)) {
            done.run(null);
            return;
        }
        final byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        final String proof = Base64.encodeToString(bytes, Base64.NO_PADDING | Base64.NO_WRAP | Base64.URL_SAFE);
        Utilities.externalNetworkQueue.postRunnable(() -> {
            String link = null;
            try {
                link = request("/api/telegram-pair", new JSONObject().put("action", "begin")
                        .put("telegramId", Long.toString(user)).put("proof", proof), null).getString("url");
            } catch (Exception ignored) {}
            final String url = link;
            AndroidUtilities.runOnUIThread(() -> {
                if (!sameWallet(account, user) || connected(account) || url == null
                        || !url.matches("https://t\\.me/[A-Za-z0-9_]{5,32}\\?start=p_[A-Za-z0-9_-]{32}")) {
                    done.run(null);
                    return;
                }
                LocalProfile.preferences(account).edit().putString(TELEGRAM_PROOF, proof)
                        .putLong(TELEGRAM_EXPIRES, System.currentTimeMillis() + 300000).apply();
                done.run(url);
                resumeTelegramPairing(account);
            });
        });
    }

    public static void resumeTelegramPairing(int account) {
        if (checkingTelegram[account] || ApplicationLoader.mainInterfacePaused
                || !available() || !LocalProfile.isEnabled(account) || connected(account)) return;
        final long user = UserConfig.getInstance(account).getClientUserId();
        final SharedPreferences prefs = LocalProfile.preferences(account);
        final String proof = prefs.getString(TELEGRAM_PROOF, null);
        if (proof == null) return;
        if (prefs.getLong(TELEGRAM_EXPIRES, 0) <= System.currentTimeMillis()) {
            prefs.edit().remove(TELEGRAM_PROOF).remove(TELEGRAM_EXPIRES).apply();
            return;
        }
        checkingTelegram[account] = true;
        Utilities.externalNetworkQueue.postRunnable(() -> {
            String status = "";
            try {
                status = request("/api/telegram-pair", new JSONObject().put("action", "claim").put("proof", proof), null)
                        .getString("status");
            } catch (Exception ignored) {}
            final String response = status;
            AndroidUtilities.runOnUIThread(() -> {
                checkingTelegram[account] = false;
                if (!sameWallet(account, user) || connected(account) || !proof.equals(prefs.getString(TELEGRAM_PROOF, null))) return;
                if ("connected".equals(response)) {
                    finishPairing(account, proof);
                } else if ("expired".equals(response)) {
                    prefs.edit().remove(TELEGRAM_PROOF).remove(TELEGRAM_EXPIRES).apply();
                } else {
                    AndroidUtilities.runOnUIThread(() -> resumeTelegramPairing(account), "pending".equals(response) ? 2500 : 5000);
                }
            });
        });
    }

    public static void sync(int account) {
        if (!available() || !LocalProfile.isEnabled(account) || syncing[account]) return;
        final long userId = UserConfig.getInstance(account).getClientUserId();
        final SharedPreferences prefs = LocalProfile.preferences(account);
        final String token = token(account);
        if (token == null) return;
        final long cursor = prefs.getLong(CURSOR, 0);
        final long observedBalance = LocalProfile.balance(account);
        VisuGramSync.refresh(account);
        syncing[account] = true;
        Utilities.externalNetworkQueue.postRunnable(() -> {
            JSONObject response = null;
            boolean expired = false;
            try {
                response = request(new JSONObject().put("action", "adjustments")
                        .put("after", Long.toString(cursor))
                        .put("balance", Long.toString(observedBalance)), token);
            } catch (MissingSession ignored) {
                expired = true;
            } catch (Exception ignored) {
                // The wallet retries when refreshed or reopened.
            }
            final JSONObject result = response;
            final boolean clearToken = expired;
            AndroidUtilities.runOnUIThread(() -> {
                syncing[account] = false;
                if (!sameWallet(account, userId)) return;
                if (!token.equals(token(account))) {
                    sync(account);
                    return;
                }
                if (clearToken) {
                    prefs.edit().remove(TOKEN).apply();
                } else if (result != null && apply(account, prefs, cursor, result.optJSONArray("rows"))) {
                    sync(account);
                }
            });
        });
    }

    private static boolean sameWallet(int account, long userId) {
        return LocalProfile.isEnabled(account) && UserConfig.getInstance(account).getClientUserId() == userId;
    }

    private static boolean apply(int account, SharedPreferences prefs, long cursor, JSONArray rows) {
        if (rows == null || rows.length() == 0 || prefs.getLong(CURSOR, 0) != cursor) return false;
        try {
            final JSONArray history = new JSONArray(prefs.getString(HISTORY, "[]"));
            for (int i = 0; i < rows.length(); i++) {
                final JSONObject item = rows.getJSONObject(i);
                final long next = Long.parseLong(item.getString("seq"));
                final long delta = Long.parseLong(item.getString("delta_nano"));
                final String reason = item.getString("reason");
                if (next <= cursor || delta == 0 || delta == Long.MIN_VALUE || reason.trim().isEmpty()) return false;
                cursor = next;
                history.put(item);
            }
            prefs.edit().putLong(CURSOR, cursor)
                    .putString(HISTORY, history.toString()).apply();
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.walletUpdate, GramWallet.getInstance(account));
            return true;
        } catch (Exception error) {
            FileLog.e(error);
            return false;
        }
    }

    public static boolean hasHistory(int account) {
        return LocalProfile.isEnabled(account) && LocalProfile.preferences(account).getLong(CURSOR, 0) > 0;
    }

    public static ArrayList<TL_wallet.walletTransaction> history(int account) {
        final ArrayList<TL_wallet.walletTransaction> transactions = new ArrayList<>();
        if (!LocalProfile.isEnabled(account)) return transactions;
        try {
            final JSONArray rows = new JSONArray(LocalProfile.preferences(account).getString(HISTORY, "[]"));
            for (int i = rows.length() - 1; i >= 0; i--) {
                final JSONObject row = rows.getJSONObject(i);
                final long delta = Long.parseLong(row.getString("delta_nano"));
                final TL_wallet.walletTransaction transaction = new TL_wallet.walletTransaction();
                transaction.id = ROW_PREFIX + row.getString("id");
                transaction.incoming = delta > 0;
                transaction.amount = Math.abs(delta);
                transaction.date = row.getInt("date");
                transaction.comment = row.getString("reason");
                if (transaction.incoming) {
                    final TL_wallet.walletTransactionPeerUser sender = new TL_wallet.walletTransactionPeerUser();
                    sender.user_id = OWNER_ID;
                    sender.address = "";
                    transaction.peer = sender;
                } else {
                    transaction.peer = new TL_wallet.walletTransactionPeerUnsupported();
                }
                transactions.add(transaction);
            }
        } catch (Exception error) {
            FileLog.e(error);
        }
        return transactions;
    }

    static final class MissingSession extends Exception {
    }

    static final class RequestFailed extends Exception {
        final int status;
        RequestFailed(int status) {
            this.status = status;
        }
    }

    static String token(int account) {
        return paused(account) ? null : LocalProfile.preferences(account).getString(TOKEN, null);
    }

    private static JSONObject request(JSONObject body, String token) throws Exception {
        return request("/api/wallet", body, token);
    }

    static JSONObject request(String path, JSONObject body, String token) throws Exception {
        final URL url = new URL(BuildConfig.VISUGRAM_PANEL_ORIGIN + path);
        if (!"https".equals(url.getProtocol())) throw new IllegalStateException("HTTPS required");
        final HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("Content-Type", "application/json");
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            final int status = connection.getResponseCode();
            if (status == 401) throw new MissingSession();
            if (status != 200) throw new RequestFailed(status);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream result = new ByteArrayOutputStream()) {
                final byte[] buffer = new byte[2048];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (result.size() + count > 1600000) throw new IllegalStateException("Wallet response too large");
                    result.write(buffer, 0, count);
                }
                return new JSONObject(new String(result.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }
}
