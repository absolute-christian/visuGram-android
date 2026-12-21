package org.telegram.messenger;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_wallet;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Stars.LocalGifts;
import org.telegram.ui.Stars.StarsController;
import org.telegram.ui.Wallet.GramWallet;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class VisuGramSync {
    public static final int PHONE = 1, USERNAMES = 2, WORN_GIFT = 4, RATING = 8;
    public static final int FIRST_CLOUD_GIFT = -2_040_000_000;
    private static final int FIRST_CLOUD_GIFT_EVENT = -2_020_000_000;
    public static final int FIRST_CLOUD_TRANSFER = -1_950_000_000;
    private static final String GRAM = "sync_gram", STARS = "sync_stars", DIRTY = "sync_profile_dirty";
    private static final String GENERATION = "sync_profile_generation";
    private static final String OUTBOX = "sync_out_";
    private static final String INBOX_PREVIEW = "sync_inbox_preview_";
    private static final Runnable INBOX_POLL = new Runnable() {
        @Override public void run() {
            for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
                if (UserConfig.getInstance(account).isClientActivated() && enabled(account)) {
                    pollInbox(account, null);
                    if (System.currentTimeMillis() - session(account).lastState > 120000) refresh(account);
                }
            }
            if (!ApplicationLoader.mainInterfacePaused && hasEnabledAccounts()) AndroidUtilities.runOnUIThread(this, 15000);
        }
    };
    private static final Session[] sessions = new Session[UserConfig.MAX_ACCOUNT_COUNT];

    private VisuGramSync() {}

    private static final class Session {
        final long user;
        final HashMap<Long, ViewData> profiles = new HashMap<>();
        final HashMap<Long, ViewData> chats = new HashMap<>();
        boolean refreshing, loadingLedger, loadingInbox, restoredInbox;
        final ArrayList<Runnable> inboxWaiters = new ArrayList<>();
        final ArrayList<TL_wallet.walletTransaction> ledger = new ArrayList<>();
        long lastIdentity, lastState, queuedSequence;
        Session(long user) { this.user = user; }
    }

    private static final class ViewData {
        int references;
        long received = -1;
        long gram = -1;
        JSONObject profile;
        TL_stars.SavedStarGift statusGift;
        final ArrayList<TL_stars.SavedStarGift> gifts = new ArrayList<>();
        final ArrayList<MessageObject> money = new ArrayList<>();
        final HashMap<Long, String> giftKeys = new HashMap<>();
        final java.util.HashSet<String> transferOperations = new java.util.HashSet<>();
        final HashMap<Long, Integer> pinOrder = new HashMap<>();
        boolean loaded, loading;
        final ArrayList<Runnable> observers = new ArrayList<>();
    }

    private record Work(String key, JSONObject payload) {}

    private static Session session(int account) {
        final long user = UserConfig.getInstance(account).getClientUserId();
        Session result = sessions[account];
        if (result == null || result.user != user) sessions[account] = result = new Session(user);
        return result;
    }

    public static boolean enabled(int account) {
        return VisuGramWalletSync.available() && LocalProfile.isEnabled(account)
                && VisuGramWalletSync.token(account) != null;
    }

    public static long balance(int account, boolean stars, long fallback) {
        if (!enabled(account)) return fallback;
        return LocalProfile.dataPreferences(account).getLong(stars ? STARS : GRAM, fallback);
    }

    public static void spendLocally(int account, SharedPreferences.Editor editor, long gram, long stars) {
        if (!enabled(account)) return;
        if (gram != 0) editor.putLong(GRAM, Math.max(0, LocalProfile.balance(account) - gram));
        if (stars != 0) editor.putLong(STARS, Math.max(0, LocalProfile.stars(account) - stars));
    }

    public static void profileChanged(int account, SharedPreferences.Editor editor, int fields) {
        if (!enabled(account)) return;
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        editor.putInt(DIRTY, prefs.getInt(DIRTY, 0) | fields)
                .putLong(GENERATION, prefs.getLong(GENERATION, 0) + 1);
    }

    private static String deviceId(int account) {
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        String id = prefs.getString("sync_device_id", null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            prefs.edit().putString("sync_device_id", id).apply();
        }
        return id;
    }

    public static String giftKey(int account, long savedId) {
        final String remote = LocalProfile.dataPreferences(account).getString("sync_gift_" + savedId, null);
        if (remote != null) return remote;
        final Session session = session(account);
        for (ViewData view : session.profiles.values()) {
            final String key = view.giftKeys.get(savedId);
            if (key != null) return key;
        }
        for (ViewData view : session.chats.values()) {
            final String key = view.giftKeys.get(savedId);
            if (key != null) return key;
        }
        return UUID.nameUUIDFromBytes((deviceId(account) + ":gift:" + savedId).getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static void queueGift(int account, SharedPreferences.Editor editor, long dialogId, TL_stars.SavedStarGift gift,
                                 String kind, long grams, long stars, long refund) {
        queueGift(account, editor, dialogId, gift, kind, grams, stars, refund, null, null);
    }

    public static void queueGift(int account, SharedPreferences.Editor editor, long dialogId, TL_stars.SavedStarGift gift,
                                 String kind, long grams, long stars, long refund, JSONArray parts, Integer pin) {
        if (!enabled(account) || dialogId <= 0 || gift == null && !"consume".equals(kind)) return;
        try {
            final JSONObject payload = new JSONObject().put("action", "gift").put("kind", kind)
                    .put("parts", parts).put("pin", pin).put("recipient", Long.toString(dialogId));
            if (gift == null) {
                queue(account, editor, payload);
                return;
            }
            final String uuid = giftKey(account, gift.saved_id);
            payload.put("giftId", uuid)
                    .put("date", gift.date).put("anonymous", gift.name_hidden).put("hidden", gift.unsaved)
                    .put("gram", Long.toString(grams)).put("stars", Long.toString(stars)).put("refund", Long.toString(refund))
                    .put("convert", Long.toString(Math.max(0, gift.convert_stars)));
            if (!"remove".equals(kind)) {
                payload.put("wire", LocalGifts.syncWire(gift));
                final String title = gift.gift.title;
                payload.put("title", title == null || title.isEmpty() ? "Gift" : title);
            }
            queue(account, editor, payload);
        } catch (RuntimeException | JSONException error) {
            FileLog.e(error);
        }
    }

    public static String transferKey(int account, int id) {
        return UUID.nameUUIDFromBytes((deviceId(account) + ":gram:" + id).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static void queue(int account, SharedPreferences.Editor editor, JSONObject payload) throws JSONException {
        final String op = payload.optString("operationId", UUID.randomUUID().toString());
        final Session session = session(account);
        final long sequence = Math.max(session.queuedSequence, LocalProfile.dataPreferences(account).getLong("sync_queue_seq", 0)) + 1;
        session.queuedSequence = sequence;
        payload.put("operationId", op).put("order", sequence);
        editor.putLong("sync_queue_seq", sequence).putString(OUTBOX + op, payload.toString());
    }

    private static ArrayList<Work> outbox(SharedPreferences prefs) {
        final ArrayList<Work> tasks = new ArrayList<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getKey().startsWith(OUTBOX) && entry.getValue() instanceof String) {
                try {
                    tasks.add(new Work(entry.getKey(), new JSONObject((String) entry.getValue())));
                } catch (JSONException error) {
                    FileLog.e(error);
                }
            }
        }
        tasks.sort(Comparator.comparingLong(work -> work.payload().optLong("order")));
        return tasks;
    }

    private static boolean sameSession(int account, Session session, String token) {
        return enabled(account) && session.user == UserConfig.getInstance(account).getClientUserId()
                && token.equals(VisuGramWalletSync.token(account));
    }

    private static JSONObject call(JSONObject payload, String token) throws Exception {
        return VisuGramWalletSync.request("/api/sync", payload, token);
    }

    private static JSONObject action(String action) throws JSONException {
        return new JSONObject().put("action", action);
    }

    public static void refresh(int account) {
        if (!enabled(account)) return;
        final Session session = session(account);
        if (session.refreshing) return;
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        final String token = VisuGramWalletSync.token(account);
        final long generation = prefs.getLong(GENERATION, 0);
        final int dirty = prefs.getInt(DIRTY, 0);
        final String localPhone = prefs.getString("phone", "");
        final String localUsernames = prefs.getString("usernames", "[]");
        final String primary = prefs.getString("primary_username", "");
        final long worn = prefs.getLong("profile_gift", 0);
        final String wornChoice = prefs.getString("sync_worn_choice", "");
        final String wornKey = worn == 0 ? null : !wornChoice.isEmpty() ? wornChoice : giftKey(account, worn);
        final String localRating = prefs.getString("profile_rating", "");
        final ArrayList<Work> pending = outbox(prefs);
        final long queuedSequence = prefs.getLong("sync_queue_seq", 0);
        final TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        final boolean sendIdentity = self != null && System.currentTimeMillis() - session.lastIdentity > 300000;
        session.refreshing = true;
        Utilities.externalNetworkQueue.postRunnable(() -> {
            final ArrayList<String> completed = new ArrayList<>(), published = new ArrayList<>();
            JSONObject state = null;
            boolean profileApplied = false, identityApplied = false;
            int rejected = 0;
            try {
                final int count = Math.min(40, pending.size());
                for (int i = 0; i < count; i++) {
                    final Work work = pending.get(i);
                    try {
                        call(work.payload(), token);
                        completed.add(work.key());
                        final String gift = work.payload().optString("giftId");
                        if (!gift.isEmpty()) published.add(gift);
                    } catch (VisuGramWalletSync.RequestFailed error) {
                        if (error.status != 400 && error.status != 404 && error.status != 409) throw error;
                        completed.add(work.key());
                        rejected++;
                    }
                }
                state = call(action("state"), token);
                final JSONObject remote = state.optJSONObject("profile");
                if ((dirty != 0) && (pending.size() <= 40 || (dirty & WORN_GIFT) == 0)) {
                    final JSONObject patch = action("profileWrite").put("revision", remote == null ? "0" : remote.getString("revision"));
                    patch.put("phone", remote == null || (dirty & PHONE) != 0 ? localPhone : remote.optString("phone"));
                    patch.put("usernames", remote == null || (dirty & USERNAMES) != 0
                            ? new JSONArray(localUsernames) : remote.optJSONArray("usernames"));
                    if (remote == null || (dirty & USERNAMES) != 0) patch.put("primary", primary);
                    patch.put("worn", (remote == null || (dirty & WORN_GIFT) != 0) ? wornKey == null ? JSONObject.NULL : wornKey : remote.opt("worn"));
                    if ((dirty & RATING) != 0) patch.put("rating", localRating.isEmpty() ? JSONObject.NULL : new JSONObject(localRating));
                    state = call(patch, token);
                    profileApplied = true;
                }
                if (sendIdentity) {
                    call(identity(account, self), token);
                    identityApplied = true;
                }
            } catch (Exception error) {
                // Retry pending actions when the profile, chat or wallet is opened again.
            }
            final JSONObject result = state;
            final boolean wroteProfile = profileApplied, wroteIdentity = identityApplied;
            final int failures = rejected;
            AndroidUtilities.runOnUIThread(() -> {
                session.refreshing = false;
                if (!sameSession(account, session, token)) return;
                final SharedPreferences.Editor editor = prefs.edit();
                for (String key : completed) editor.remove(key);
                for (String gift : published) editor.putBoolean("sync_published_" + gift, true);
                if (wroteIdentity) session.lastIdentity = System.currentTimeMillis();
                final long currentGeneration = prefs.getLong(GENERATION, 0);
                final JSONObject profile = result == null ? null : result.optJSONObject("profile");
                final String previousRevision = prefs.getString("sync_profile_revision", "");
                final boolean profileChanged = profile != null && !previousRevision.equals(profile.optString("revision"));
                if (profile != null && currentGeneration == generation && (dirty == 0 || wroteProfile)) {
                    final String remoteWorn = profile.isNull("worn") ? "" : profile.optString("worn", "");
                    final JSONObject rating = profile.optJSONObject("rating");
                    editor.putInt(DIRTY, 0).putString("phone", profile.optString("phone").replaceFirst("^\\+", ""))
                            .putString("usernames", profile.optJSONArray("usernames").toString())
                            .putString("sync_remote_worn", remoteWorn)
                            .putString("sync_profile_revision", profile.optString("revision"))
                            .putString("profile_rating", rating == null ? "" : rating.toString())
                            .putString("primary_username", profile.isNull("primary") ? "" : profile.optString("primary"));
                    if (wornKey != null && !wornKey.equals(remoteWorn)) editor.putLong("profile_gift", 0).remove("sync_worn_choice");
                }
                final boolean moneyChanged = result != null && (readLong(result, "gram", -1) != prefs.getLong(GRAM, -1)
                        || readLong(result, "stars", -1) != prefs.getLong(STARS, -1));
                if (moneyChanged) updateMoney(editor, result);
                editor.apply();
                if (result != null) {
                    session.lastState = System.currentTimeMillis();
                    final ViewData own = ownProfile(session);
                    if (!own.loaded) loadView(account, session, session.user, own, false);
                    if (moneyChanged) notifyMoney(account);
                    if (profileChanged || wroteProfile) NotificationCenter.getInstance(account).postNotificationName(
                            NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
                }
                if (failures > 0) {
                    org.telegram.ui.ActionBar.BaseFragment fragment = org.telegram.ui.LaunchActivity.getSafeLastFragment();
                    if (fragment != null && fragment.getCurrentAccount() == account) {
                        org.telegram.ui.Components.BulletinFactory.of(fragment).createErrorBulletin(
                                LocaleController.getString(R.string.VisuGramSyncRejected)).show();
                    }
                }
                if (result != null && (pending.size() > 40 && completed.size() == 40 || currentGeneration != generation
                        || prefs.getLong("sync_queue_seq", 0) != queuedSequence)) {
                    refresh(account);
                } else if (!completed.isEmpty() || wroteProfile || profileChanged) {
                    reloadVisible(account, session);
                }
            });
        });
    }

    private static JSONObject identity(int account, TLRPC.User user) throws JSONException {
        final JSONObject data = action("identity").put("username", user.username)
                .put("displayName", UserObject.getUserName(user));
        if (user.photo == null || user.photo.photo_small == null) return data;
        final File path = FileLoader.getInstance(account).getPathToAttach(user.photo.photo_small, true);
        if (!path.isFile()) return data;
        final Bitmap image = BitmapFactory.decodeFile(path.getAbsolutePath());
        if (image == null) return data;
        final Bitmap thumbnail = Bitmap.createScaledBitmap(image, 48, 48, true);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        thumbnail.compress(Bitmap.CompressFormat.JPEG, 72, output);
        if (thumbnail != image) thumbnail.recycle();
        image.recycle();
        if (output.size() <= 5900) data.put("avatar", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
        return data;
    }

    private static long readLong(JSONObject value, String key, long fallback) {
        try {
            return Long.parseLong(value.optString(key));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static void updateMoney(SharedPreferences.Editor editor, JSONObject state) {
        if (state.has("gram") && state.has("stars")) {
            editor.putLong(GRAM, readLong(state, "gram", 0)).putLong(STARS, readLong(state, "stars", 0));
        }
    }

    private static void notifyMoney(int account) {
        final NotificationCenter notifications = NotificationCenter.getInstance(account);
        notifications.postNotificationName(NotificationCenter.walletUpdate, GramWallet.getInstance(account));
        notifications.postNotificationName(NotificationCenter.starBalanceUpdated);
    }

    public static void sendGram(int account, long peer, long amount, String comment,
                                Utilities.Callback2<Integer, String> done) {
        final Session session = session(account);
        final String token = VisuGramWalletSync.token(account);
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        final String pendingKey = "sync_pending_gram_" + UUID.nameUUIDFromBytes(
                (peer + ":" + amount + ":" + comment).getBytes(StandardCharsets.UTF_8));
        String existing = prefs.getString(pendingKey, null);
        if (existing == null) {
            existing = UUID.randomUUID().toString();
            prefs.edit().putString(pendingKey, existing).apply();
        }
        final String operation = existing;
        Utilities.externalNetworkQueue.postRunnable(() -> {
            JSONObject response = null;
            boolean rejected = false;
            try {
                response = call(action("gram").put("operationId", operation)
                        .put("recipient", Long.toString(peer)).put("amount", Long.toString(amount))
                        .put("reason", comment == null ? "" : comment), token);
            } catch (VisuGramWalletSync.RequestFailed error) {
                rejected = error.status == 400 || error.status == 409;
            } catch (Exception ignored) {
            }
            final JSONObject result = response;
            final boolean rejectedByServer = rejected;
            AndroidUtilities.runOnUIThread(() -> {
                if (!sameSession(account, session, token)) {
                    done.run(0, "VISUGRAM_SYNC_FAILED");
                    return;
                }
                if (result == null) {
                    if (rejectedByServer) prefs.edit().remove(pendingKey).apply();
                    done.run(0, rejectedByServer ? "BALANCE_TOO_LOW" : "VISUGRAM_SYNC_FAILED");
                    return;
                }
                final SharedPreferences.Editor editor = prefs.edit().remove(pendingKey);
                updateMoney(editor, result);
                editor.apply();
                notifyMoney(account);
                final int id = sequenceId(FIRST_CLOUD_TRANSFER, result.optLong("seq"));
                final ViewData chat = session.chats.get(peer);
                if (chat != null) {
                    try {
                        final MessageObject message = moneyMessage(account, peer, new JSONObject().put("seq", result.getString("seq"))
                                .put("sender_id", session.user).put("amount_nano", amount)
                                .put("reason", comment).put("date", org.telegram.tgnet.ConnectionsManager.getInstance(account).getCurrentTime()));
                        if (message != null) chat.money.add(message);
                    } catch (JSONException error) {
                        FileLog.e(error);
                    }
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, peer, id);
                    loadView(account, session, peer, chat, true);
                }
                done.run(id, null);
            });
        });
    }

    public static void refreshLedger(int account) {
        if (!enabled(account)) return;
        final Session session = session(account);
        if (session.loadingLedger) return;
        final String token = VisuGramWalletSync.token(account);
        session.loadingLedger = true;
        Utilities.externalNetworkQueue.postRunnable(() -> {
            final ArrayList<JSONObject> rows = new ArrayList<>();
            boolean ok = false;
            try {
                readPages("history", "ledger", session.user, "before", token, rows, null);
                ok = true;
            } catch (Exception ignored) {}
            final boolean fetched = ok;
            AndroidUtilities.runOnUIThread(() -> {
                session.loadingLedger = false;
                if (!fetched || !sameSession(account, session, token)) return;
                session.ledger.clear();
                for (JSONObject row : rows) {
                    final TL_wallet.walletTransaction transaction = new TL_wallet.walletTransaction();
                    transaction.id = "visugram-transfer:" + row.optString("id");
                    transaction.incoming = row.optLong("recipient_id") == session.user;
                    transaction.amount = readLong(row, "amount_nano", 0);
                    transaction.comment = row.optString("reason");
                    transaction.date = row.optInt("date");
                    final TL_wallet.walletTransactionPeerUser peer = new TL_wallet.walletTransactionPeerUser();
                    peer.user_id = row.optLong(transaction.incoming ? "sender_id" : "recipient_id");
                    peer.address = "";
                    transaction.peer = peer;
                    session.ledger.add(transaction);
                }
                notifyMoney(account);
            });
        });
    }

    public static ArrayList<TL_wallet.walletTransaction> ledger(int account) {
        return enabled(account) ? new ArrayList<>(session(account).ledger) : new ArrayList<>();
    }

    public static boolean isLedgerEntry(TL_wallet.walletTransaction transaction) {
        return transaction.id != null && transaction.id.startsWith("visugram-transfer:");
    }

    static boolean hasEnabledAccounts() {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            if (UserConfig.getInstance(account).isClientActivated() && enabled(account)) return true;
        }
        return false;
    }

    public static void updateScheduling() {
        if (hasEnabledAccounts()) {
            VisuGramInboxWorker.schedule();
            if (!ApplicationLoader.mainInterfacePaused) startInbox();
        } else {
            stopInbox();
            VisuGramInboxWorker.cancel();
        }
    }

    public static void startInbox() {
        AndroidUtilities.cancelRunOnUIThread(INBOX_POLL);
        if (hasEnabledAccounts()) INBOX_POLL.run();
    }

    public static void stopInbox() {
        AndroidUtilities.cancelRunOnUIThread(INBOX_POLL);
    }

    static void pollInbox(int account, Runnable finished) {
        if (!enabled(account)) {
            if (finished != null) finished.run();
            return;
        }
        final Session session = session(account);
        if (finished != null) session.inboxWaiters.add(finished);
        if (session.loadingInbox) return;
        session.loadingInbox = true;
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        final String token = VisuGramWalletSync.token(account);
        if (!session.restoredInbox && !ApplicationLoader.mainInterfacePaused) {
            session.restoredInbox = true;
            final int cutoff = (int) (System.currentTimeMillis() / 1000L) - 7 * 86400;
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (!entry.getKey().startsWith(INBOX_PREVIEW) || !(entry.getValue() instanceof String)) continue;
                try {
                    final JSONObject preview = new JSONObject((String) entry.getValue());
                    if (preview.optInt("date") >= cutoff) deliverInbox(account, session, preview, false);
                    else prefs.edit().remove(entry.getKey()).apply();
                } catch (JSONException ignored) {
                    prefs.edit().remove(entry.getKey()).apply();
                }
            }
        }
        final long cursor = prefs.getLong("sync_inbox_cursor", 0);
        Utilities.externalNetworkQueue.postRunnable(() -> {
            JSONObject response = null;
            final HashMap<Long, TLRPC.User> cached = new HashMap<>();
            try {
                response = call(action("inbox").put("after", Long.toString(cursor)), token);
                final JSONArray rows = response.getJSONArray("rows");
                for (int i = 0; i < rows.length(); i++) {
                    final long peer = rows.getJSONObject(i).optLong("sender_id");
                    if (peer > 0 && !cached.containsKey(peer)) {
                        cached.put(peer, MessagesStorage.getInstance(account).getUserSync(peer));
                    }
                }
            } catch (Exception ignored) {
                // The cursor is only advanced for handled events.
            }
            final JSONObject page = response;
            AndroidUtilities.runOnUIThread(() -> {
                session.loadingInbox = false;
                if (page != null && sameSession(account, session, token)) {
                    final JSONArray rows = page.optJSONArray("rows");
                    if (rows != null) {
                        final MessagesController controller = MessagesController.getInstance(account);
                        for (TLRPC.User user : cached.values()) {
                            if (user != null && controller.getUser(user.id) == null) controller.putUser(user, true);
                        }
                        long delivered = cursor;
                        final SharedPreferences.Editor changes = prefs.edit();
                        for (int i = 0; i < rows.length(); i++) {
                            final JSONObject row = rows.optJSONObject(i);
                            if (row == null) break;
                            delivered = readLong(row, "cursor", delivered);
                            final long peer = row.optLong("sender_id");
                            if (peer > 0) changes.putString(INBOX_PREVIEW + peer, row.toString());
                            deliverInbox(account, session, row, true);
                        }
                        if (delivered != cursor) {
                            changes.putLong("sync_inbox_cursor", delivered).apply();
                            if (!ApplicationLoader.mainInterfacePaused) {
                                refresh(account);
                                final org.telegram.ui.ActionBar.BaseFragment top = LaunchActivity.getSafeLastFragment();
                                if (top instanceof org.telegram.ui.Wallet.WalletActivity && top.getCurrentAccount() == account) {
                                    refreshLedger(account);
                                }
                                reloadVisible(account, session);
                            }
                        }
                        if (page.optBoolean("more") && delivered > cursor) {
                            pollInbox(account, null);
                            return;
                        }
                    }
                }
                final ArrayList<Runnable> waiters = new ArrayList<>(session.inboxWaiters);
                session.inboxWaiters.clear();
                for (Runnable waiter : waiters) waiter.run();
            });
        });
    }

    private static void deliverInbox(int account, Session session, JSONObject row, boolean live) {
        final long peer = row.optLong("sender_id");
        final boolean gram = "gram".equals(row.optString("kind"));
        if (peer <= 0) {
            if (live && !gram && row.optBoolean("anonymous")) {
                NotificationsController.getInstance(account).showSyncedIncomingFallback(readLong(row, "cursor", 0), row.optLong("date"), null);
            }
            return;
        }
        final MessagesController controller = MessagesController.getInstance(account);
        final String username = row.optString("username", "");
        if (controller.getUser(peer) == null && !row.isNull("username") && username.matches("[A-Za-z0-9_]{1,32}")) {
            controller.getUserNameResolver().resolve(username, resolved -> {
                if (resolved != null && resolved == peer) {
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
                }
            });
        }
        final ViewData chat = session.chats.get(peer);
        final MessageObject message;
        if (gram) {
            message = moneyMessage(account, peer, row, "transfer_seq", live);
            if (message != null && chat != null) {
                chat.money.removeIf(item -> item.getId() == message.getId());
                chat.money.add(message);
            }
        } else {
            final int id = sequenceId(FIRST_CLOUD_GIFT_EVENT, row.optLong("gift_seq"));
            final TL_stars.SavedStarGift gift = id == 0 ? null : LocalGifts.readSyncGift(row, id);
            if (gift == null) return;
            if (chat != null) {
                chat.gifts.removeIf(item -> item.msg_id == id);
                chat.gifts.add(gift);
                chat.giftKeys.put((long) id, row.optString("gift_id"));
            }
            message = LocalGifts.asMessage(account, peer, gift);
        }
        if (message == null) return;
        final org.telegram.ui.ActionBar.BaseFragment active = LaunchActivity.getSafeLastFragment();
        final boolean read = !ApplicationLoader.mainInterfacePaused && active instanceof ChatActivity
                && active.getCurrentAccount() == account && ((ChatActivity) active).getDialogId() == peer;
        final boolean haveSender = controller.getUser(peer) != null;
        controller.showSyncedInboxMessage(message, read, live, haveSender);
        if (live && !read && !haveSender) {
            NotificationsController.getInstance(account).showSyncedIncomingFallback(readLong(row, "cursor", 0), row.optLong("date"), message);
        }
    }

    private static ViewData ownProfile(Session session) {
        return session.profiles.computeIfAbsent(session.user, peer -> {
            final ViewData own = new ViewData();
            own.references = 1;
            return own;
        });
    }

    public static Runnable watch(int account, long peer, boolean chat, Runnable changed) {
        if (!enabled(account) || peer <= 0) return () -> {};
        final Session session = session(account);
        final HashMap<Long, ViewData> map = chat ? session.chats : session.profiles;
        final ViewData view = !chat && peer == session.user ? ownProfile(session) : map.computeIfAbsent(peer, id -> new ViewData());
        view.references++;
        view.observers.add(changed);
        loadView(account, session, peer, view, chat);
        if (!chat && peer == session.user) refresh(account);
        return () -> {
            view.observers.remove(changed);
            if (--view.references == 0 && map.get(peer) == view) {
                map.remove(peer);
                if (!chat) refreshGifts(account, peer);
            }
        };
    }

    private static void reloadVisible(int account, Session session) {
        for (Map.Entry<Long, ViewData> entry : session.profiles.entrySet()) {
            loadView(account, session, entry.getKey(), entry.getValue(), false);
        }
        for (Map.Entry<Long, ViewData> entry : session.chats.entrySet()) {
            loadView(account, session, entry.getKey(), entry.getValue(), true);
        }
    }

    private static void loadView(int account, Session session, long peer, ViewData view, boolean chat) {
        if (view.loading || !enabled(account)) return;
        view.loading = true;
        final String token = VisuGramWalletSync.token(account);
        Utilities.externalNetworkQueue.postRunnable(() -> {
            try {
                final ArrayList<JSONObject> gifts = new ArrayList<>(), money = new ArrayList<>();
                JSONObject profile = null;
                final long[] wallet = { -1, -1 };
                if (chat) {
                    readPages("history", "gifts", peer, "before", token, gifts, null);
                    readPages("history", "gram", peer, "before", token, money, null);
                } else {
                    profile = readPages("profile", null, peer, "after", token, gifts, wallet);
                }
                final JSONObject receivedProfile = profile;
                AndroidUtilities.runOnUIThread(() -> {
                    view.loading = false;
                    if (!sameSession(account, session, token) || view.references <= 0) return;
                    view.profile = receivedProfile;
                    view.statusGift = null;
                    final JSONObject wornItem = receivedProfile == null ? null : receivedProfile.optJSONObject("wornGift");
                    if (wornItem != null) {
                        final int id = sequenceId(FIRST_CLOUD_GIFT, wornItem.optLong("seq"));
                        if (id != 0) view.statusGift = LocalGifts.readSyncGift(wornItem, id);
                    }
                    view.received = wallet[0];
                    view.gram = wallet[1];
                    view.loaded = true;
                    view.gifts.clear();
                    view.money.clear();
                    view.giftKeys.clear();
                    view.pinOrder.clear();
                    view.transferOperations.clear();
                    final SharedPreferences.Editor keys = !chat && peer == session.user ? LocalProfile.dataPreferences(account).edit() : null;
                    if (keys != null && view.statusGift != null) {
                        keys.putString("sync_gift_" + view.statusGift.saved_id, wornItem.optString("id"));
                    }
                    for (JSONObject row : gifts) {
                        final int id = sequenceId(chat ? FIRST_CLOUD_GIFT_EVENT : FIRST_CLOUD_GIFT, row.optLong("seq"));
                        if (id == 0) continue;
                        final TL_stars.SavedStarGift gift = LocalGifts.readSyncGift(row, id);
                        if (gift == null) continue;
                        view.gifts.add(gift);
                        final String uuid = row.optString(chat ? "gift_id" : "id");
                        view.giftKeys.put((long) id, uuid);
                        view.pinOrder.put((long) id, row.optInt("pin", Integer.MAX_VALUE - 1));
                        if (keys != null && !uuid.isEmpty()) keys.putString("sync_gift_" + id, uuid);
                    }
                    if (keys != null) keys.apply();
                    for (JSONObject row : money) {
                        final MessageObject item = moneyMessage(account, peer, row);
                        if (item != null) {
                            view.money.add(item);
                            view.transferOperations.add(row.optString("id"));
                        }
                    }
                    if (chat) NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, peer);
                    else refreshGifts(account, peer);
                    for (Runnable observer : new ArrayList<>(view.observers)) observer.run();
                });
            } catch (Exception ignored) {
                AndroidUtilities.runOnUIThread(() -> view.loading = false);
            }
        });
    }

    private static JSONObject readPages(String route, String kind, long peer, String cursorKey, String token,
                                       ArrayList<JSONObject> rows, long[] wallet) throws Exception {
        JSONObject profile = null;
        String cursor = null;
        while (true) {
            final JSONObject request = action(route).put("kind", kind).put("telegramId", Long.toString(peer)).put(cursorKey, cursor);
            final JSONObject page = call(request, token);
            if (profile == null) profile = page.optJSONObject("profile");
            if (wallet != null) {
                if (page.has("received")) wallet[0] = readLong(page, "received", -1);
                if (page.has("gram")) wallet[1] = readLong(page, "gram", -1);
            }
            final JSONArray items = page.getJSONArray("rows");
            for (int i = 0; i < items.length(); i++) rows.add(items.getJSONObject(i));
            if (!page.optBoolean("more") || items.length() == 0) return profile;
            final String next = items.getJSONObject(items.length() - 1).getString("seq");
            if (next.equals(cursor)) return profile;
            cursor = next;
        }
    }

    private static MessageObject moneyMessage(int account, long peer, JSONObject row) {
        return moneyMessage(account, peer, row, "seq", false);
    }

    private static MessageObject moneyMessage(int account, long peer, JSONObject row, String sequence, boolean live) {
        final int id = sequenceId(FIRST_CLOUD_TRANSFER, row.optLong(sequence));
        final long from = row.optLong("sender_id");
        if (id == 0 || from == 0) return null;
        final TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        message.id = message.local_id = id;
        message.dialog_id = peer;
        message.out = from == UserConfig.getInstance(account).getClientUserId();
        message.from_id = new TLRPC.TL_peerUser();
        message.from_id.user_id = from;
        message.flags |= 256;
        message.peer_id = new TLRPC.TL_peerUser();
        message.peer_id.user_id = peer;
        message.date = row.optInt("date");
        message.message = "";
        final TLRPC.TL_messageActionGramTransfer action = new TLRPC.TL_messageActionGramTransfer();
        action.amount = readLong(row, "amount_nano", 0);
        action.comment = row.optString("reason");
        action.peer_address = "";
        action.transaction_id = "";
        message.action = action;
        message.premiumEffectWasPlayed = !live;
        return new MessageObject(account, message, false, true);
    }

    private static int sequenceId(int base, long sequence) {
        return sequence > 0 && sequence < 19000000 ? base + (int) sequence : 0;
    }

    private static void refreshGifts(int account, long peer) {
        final StarsController.GiftsList list = StarsController.getInstance(account).getProfileGiftsList(peer, false);
        if (list != null) {
            list.refreshLocalGifts();
            list.notifyUpdate();
        }
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.starUserGiftsLoaded, peer, list);
    }

    public static long profileGram(int account, long peer) {
        if (!enabled(account)) return -1;
        final ViewData view = session(account).profiles.get(peer);
        return view == null ? -1 : view.gram;
    }

    public static long received(int account, long peer, long fallback) {
        if (!enabled(account)) return fallback;
        final ViewData view = session(account).profiles.get(peer);
        return view == null || view.received < 0 ? fallback : view.received;
    }

    public static TL_stars.SavedStarGift wornGift(int account, long peer, String key) {
        if (!enabled(account)) return null;
        final ViewData view = session(account).profiles.get(peer);
        if (view == null || view.profile == null || !key.equals(view.profile.optString("worn", ""))) return null;
        return view.statusGift;
    }

    public static JSONObject profile(int account, long peer) {
        if (!enabled(account)) return null;
        final ViewData state = session(account).profiles.get(peer);
        return state == null ? null : state.profile;
    }

    public static ArrayList<TL_stars.SavedStarGift> gifts(int account, long peer, boolean history) {
        if (!enabled(account)) return new ArrayList<>();
        final Session session = session(account);
        final ViewData view = (history ? session.chats : session.profiles).get(peer);
        if (view == null) return new ArrayList<>();
        final ArrayList<TL_stars.SavedStarGift> gifts = new ArrayList<>(view.gifts);
        if (!history) {
            gifts.sort(java.util.Comparator.comparingInt(gift -> gift.pinned_to_top
                    ? view.pinOrder.getOrDefault(gift.saved_id, Integer.MAX_VALUE - 1) : Integer.MAX_VALUE));
        }
        return gifts;
    }

    public static void refreshView(int account, long peer, boolean chat) {
        if (!enabled(account)) return;
        final Session session = session(account);
        final ViewData current = (chat ? session.chats : session.profiles).get(peer);
        if (current != null) loadView(account, session, peer, current, chat);
    }

    public static void clearViews(int account) {
        final Session session = session(account);
        session.restoredInbox = false;
        MessagesController.getInstance(account).clearSyncedInboxPreviews();
        for (ViewData view : session.profiles.values()) {
            view.profile = null;
            view.statusGift = null;
            view.received = -1;
            view.gram = -1;
            view.loaded = false;
            view.gifts.clear();
            view.giftKeys.clear();
        }
        for (ViewData view : session.chats.values()) {
            view.gifts.clear();
            view.giftKeys.clear();
            view.money.clear();
            view.transferOperations.clear();
            view.loaded = false;
        }
    }

    public static boolean profileLoaded(int account, long peer) {
        if (!enabled(account)) return false;
        final ViewData view = session(account).profiles.get(peer);
        return view != null && view.loaded;
    }

    public static Map<String, JSONObject> pendingGifts(int account) {
        final HashMap<String, JSONObject> pending = new HashMap<>();
        for (Work work : outbox(LocalProfile.dataPreferences(account))) {
            final JSONObject payload = work.payload();
            final String gift = payload.optString("giftId");
            if (!gift.isEmpty()) pending.put(gift, payload);
            final JSONArray parts = payload.optJSONArray("parts");
            for (int i = 0; parts != null && i < parts.length(); i++) pending.put(parts.optString(i), payload);
        }
        return pending;
    }

    public static boolean giftPublished(int account, long id) {
        return LocalProfile.dataPreferences(account).getBoolean("sync_published_" + giftKey(account, id), false);
    }

    public static boolean hasTransfer(int account, long peer, int localId) {
        if (!enabled(account)) return false;
        final ViewData view = session(account).chats.get(peer);
        return view != null && view.transferOperations.contains(transferKey(account, localId));
    }

    public static ArrayList<MessageObject> transfers(int account, long peer) {
        if (!enabled(account)) return new ArrayList<>();
        final ViewData view = session(account).chats.get(peer);
        return view == null ? new ArrayList<>() : new ArrayList<>(view.money);
    }
}
