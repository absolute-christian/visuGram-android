package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tgnet.tl.TL_wallet;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;

public final class LocalProfile {
    public static final long STARS = 1_000_000;
    public static final long INITIAL_BALANCE = 100_000_000_000_000L;
    public static final String PAYMENT_BLOCKED = "LOCAL_PROFILE_PAYMENT_BLOCKED";

    private LocalProfile() {
    }

    public static SharedPreferences preferences(int account) {
        long userId = UserConfig.getInstance(account).getClientUserId();
        return ApplicationLoader.applicationContext.getSharedPreferences("local_profile_" + userId, Context.MODE_PRIVATE);
    }

    public static SharedPreferences dataPreferences(int account) {
        if (VisuGramSync.enabled(account)) {
            final long userId = UserConfig.getInstance(account).getClientUserId();
            return ApplicationLoader.applicationContext.getSharedPreferences("synced_profile_" + userId, Context.MODE_PRIVATE);
        }
        return preferences(account);
    }

    public static boolean isEnabled(int account) {
        return UserConfig.getInstance(account).getClientUserId() != 0 && preferences(account).getBoolean("enabled", false);
    }

    public static void setEnabled(int account, boolean enabled) {
        preferences(account).edit().putBoolean("enabled", enabled).apply();
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.starBalanceUpdated);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, 0L);
        org.telegram.ui.Stars.StarsController.getInstance(account).refreshLocalGiftLists();
        if (enabled) VisuGramSync.refresh(account);
        else VisuGramSync.clearViews(account);
        VisuGramSync.updateScheduling();
    }

    public static String phone(int account, long userId) {
        if (!isEnabled(account)) return "";
        if (userId == UserConfig.getInstance(account).getClientUserId()) {
            return dataPreferences(account).getString("phone", "");
        }
        final JSONObject profile = VisuGramSync.profile(account, userId);
        return profile == null ? "" : profile.optString("phone").replaceFirst("^\\+", "");
    }

    public static void setPhone(int account, String phone) {
        final SharedPreferences.Editor editor = dataPreferences(account).edit().putString("phone", phone);
        VisuGramSync.profileChanged(account, editor, VisuGramSync.PHONE);
        editor.apply();
        VisuGramSync.refresh(account);
        notifyProfileChanged(account);
    }

    public static ArrayList<TLRPC.TL_username> usernames(int account) {
        return readUsernames(dataPreferences(account).getString("usernames", "[]"));
    }

    private static ArrayList<TLRPC.TL_username> readUsernames(String encoded) {
        ArrayList<TLRPC.TL_username> result = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(encoded);
            for (int i = 0; i < array.length(); i++) {
                JSONObject value = array.getJSONObject(i);
                TLRPC.TL_username username = new TLRPC.TL_username();
                username.username = value.getString("name");
                username.active = value.getBoolean("active");
                result.add(username);
            }
        } catch (JSONException error) {
            FileLog.e(error);
        }
        return result;
    }

    public static String displayedPhone(int account, TLRPC.User user) {
        if (user == null) return "";
        final String collectible = phone(account, user.id);
        return !collectible.isEmpty() ? collectible : user.phone == null ? "" : user.phone;
    }

    public static String preferredUsername(int account, long userId) {
        if (!isEnabled(account)) return "";
        if (userId == UserConfig.getInstance(account).getClientUserId()) {
            return dataPreferences(account).getString("primary_username", "");
        }
        final JSONObject profile = VisuGramSync.profile(account, userId);
        return profile == null || profile.isNull("primary") ? "" : profile.optString("primary");
    }

    public static String displayedUsername(int account, TLRPC.User user) {
        if (user == null) return null;
        final String preferred = preferredUsername(account, user.id);
        if (!preferred.isEmpty()) return preferred;
        final String nativeUsername = UserObject.getPublicUsername(user);
        if (nativeUsername != null) return nativeUsername;
        for (TLRPC.TL_username candidate : profileUsernames(account, user)) {
            if (candidate.active && candidate.username != null && !candidate.username.isEmpty()) return candidate.username;
        }
        return null;
    }

    public static ArrayList<TLRPC.TL_username> profileUsernames(int account, TLRPC.User user) {
        if (user == null) {
            return new ArrayList<>();
        }
        ArrayList<TLRPC.TL_username> result = new ArrayList<>(user.usernames);
        if (isEnabled(account)) {
            final boolean self = user.id == UserConfig.getInstance(account).getClientUserId();
            final JSONObject profile = self ? null : VisuGramSync.profile(account, user.id);
            final ArrayList<TLRPC.TL_username> extra = self ? usernames(account)
                    : readUsernames(profile == null ? "[]" : profile.optString("usernames", "[]"));
            for (TLRPC.TL_username username : extra) {
                if (username.username.equalsIgnoreCase(user.username)) continue;
                int existingIndex = -1;
                for (int i = 0; i < result.size(); i++) {
                    if (username.username.equalsIgnoreCase(result.get(i).username)) {
                        existingIndex = i;
                        break;
                    }
                }
                if (existingIndex == -1) result.add(username);
                else result.set(existingIndex, username);
            }
        }
        final String preferred = preferredUsername(account, user.id);
        if (!preferred.isEmpty()) {
            final String nativeUsername = UserObject.getPublicUsername(user);
            if (nativeUsername != null && !nativeUsername.equalsIgnoreCase(preferred)) {
                result.removeIf(entry -> nativeUsername.equalsIgnoreCase(entry.username));
                final TLRPC.TL_username previous = new TLRPC.TL_username();
                previous.username = nativeUsername;
                previous.active = true;
                previous.editable = true;
                result.add(0, previous);
            }
            for (int i = 0; i < result.size(); i++) {
                if (preferred.equalsIgnoreCase(result.get(i).username)) {
                    result.add(0, result.remove(i));
                    break;
                }
            }
        }
        return result;
    }

    public static void setUsernames(int account, ArrayList<TLRPC.TL_username> usernames) {
        setUsernames(account, usernames, dataPreferences(account).getString("primary_username", ""));
    }

    public static void setUsernames(int account, ArrayList<TLRPC.TL_username> usernames, String preferred) {
        final ArrayList<TLRPC.TL_username> ordered = new ArrayList<>(usernames);
        for (int i = 0; i < ordered.size(); i++) {
            if (ordered.get(i).active && preferred.equalsIgnoreCase(ordered.get(i).username)) {
                ordered.add(0, ordered.remove(i));
                break;
            }
        }
        JSONArray array = new JSONArray();
        try {
            for (TLRPC.TL_username username : ordered) {
                array.put(new JSONObject().put("name", username.username).put("active", username.active));
            }
        } catch (JSONException error) {
            FileLog.e(error);
            return;
        }
        final boolean isPreferredActive = usernames.stream().anyMatch(entry -> entry.active && preferred.equalsIgnoreCase(entry.username));
        final SharedPreferences.Editor editor = dataPreferences(account).edit().putString("usernames", array.toString())
                .putString("primary_username", isPreferredActive ? preferred : "");
        VisuGramSync.profileChanged(account, editor, VisuGramSync.USERNAMES);
        editor.apply();
        VisuGramSync.refresh(account);
        notifyProfileChanged(account);
    }

    private static void notifyProfileChanged(int account) {
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL);
    }

    public static TL_stars.Tl_starsRating rating(int account, long userId) {
        if (!isEnabled(account)) return null;
        JSONObject value = null;
        if (userId == UserConfig.getInstance(account).getClientUserId()) {
            try {
                final String stored = dataPreferences(account).getString("profile_rating", "");
                if (!stored.isEmpty()) value = new JSONObject(stored);
            } catch (JSONException error) {
                FileLog.e(error);
            }
        } else {
            final JSONObject profile = VisuGramSync.profile(account, userId);
            if (profile != null) value = profile.optJSONObject("rating");
        }
        if (value == null) return null;
        final TL_stars.Tl_starsRating result = new TL_stars.Tl_starsRating();
        result.level = value.optInt("level");
        result.stars = value.optLong("stars");
        result.current_level_stars = value.optLong("current");
        result.next_level_stars = value.optLong("next");
        if (result.next_level_stars != 0) result.flags |= 1;
        return result;
    }

    public static void setRating(int account, TL_stars.Tl_starsRating rating) {
        final SharedPreferences.Editor editor = dataPreferences(account).edit();
        try {
            editor.putString("profile_rating", rating == null ? "" : new JSONObject()
                    .put("level", rating.level).put("stars", rating.stars)
                    .put("current", rating.current_level_stars).put("next", rating.next_level_stars).toString());
        } catch (JSONException error) {
            FileLog.e(error);
            return;
        }
        VisuGramSync.profileChanged(account, editor, VisuGramSync.RATING);
        editor.apply();
        VisuGramSync.refresh(account);
        notifyProfileChanged(account);
    }

    public static long stars(int account) {
        return VisuGramSync.balance(account, true, dataPreferences(account).getLong("stars", STARS));
    }

    public static long balance(int account) {
        return VisuGramSync.balance(account, false, Math.max(0, dataPreferences(account).getLong("balance", INITIAL_BALANCE)));
    }

    public static long received(int account, long userId) {
        return VisuGramSync.received(account, userId, dataPreferences(account).getLong("received_" + userId, 0));
    }

    private static final int FIRST_TRANSFER_ID = -1_999_999_999;
    private static final int END_TRANSFER_ID = -1_900_000_000;

    public static boolean isLocalTransfer(MessageObject message) {
        return message != null && message.getId() >= FIRST_TRANSFER_ID && message.getId() < END_TRANSFER_ID
                && message.messageOwner.action instanceof TLRPC.TL_messageActionGramTransfer;
    }

    public static synchronized int transfer(int account, long userId, long amount, String address, String comment, int date) {
        if (!isEnabled(account) || userId <= 0 || userId == UserConfig.getInstance(account).getClientUserId() || amount <= 0) {
            return 0;
        }
        SharedPreferences prefs = dataPreferences(account);
        long balance = balance(account);
        long received = received(account, userId);
        int id = prefs.getInt("next_wallet_transfer", FIRST_TRANSFER_ID);
        if (amount > balance || received > Long.MAX_VALUE - amount || id < FIRST_TRANSFER_ID || id >= VisuGramSync.FIRST_CLOUD_TRANSFER) {
            return 0;
        }
        String historyKey = "wallet_transfers_" + userId;
        try {
            JSONArray history = new JSONArray(prefs.getString(historyKey, "[]"));
            history.put(new JSONObject().put("id", id).put("amount", amount).put("date", date)
                    .put("address", address == null ? "" : address).put("comment", comment == null ? "" : comment));
            final SharedPreferences.Editor editor = prefs.edit()
                    .putLong("balance", balance - amount)
                    .putLong("received_" + userId, received + amount)
                    .putInt("next_wallet_transfer", id + 1)
                    .putString(historyKey, history.toString());
            editor.apply();
            return id;
        } catch (JSONException error) {
            FileLog.e(error);
            return 0;
        }
    }

    public static ArrayList<MessageObject> walletMessages(int account, long userId) {
        ArrayList<MessageObject> messages = new ArrayList<>();
        if (!isEnabled(account) || userId <= 0) return messages;
        messages.addAll(VisuGramSync.transfers(account, userId));
        try {
            JSONArray history = new JSONArray(dataPreferences(account).getString("wallet_transfers_" + userId, "[]"));
            for (int i = 0; i < history.length(); i++) {
                JSONObject record = history.getJSONObject(i);
                final int id = record.getInt("id");
                if (VisuGramSync.hasTransfer(account, userId, id)) continue;
                TLRPC.TL_messageService message = new TLRPC.TL_messageService();
                message.id = message.local_id = id;
                message.dialog_id = userId;
                message.out = true;
                message.from_id = new TLRPC.TL_peerUser();
                message.from_id.user_id = UserConfig.getInstance(account).getClientUserId();
                message.flags |= 256;
                message.peer_id = new TLRPC.TL_peerUser();
                message.peer_id.user_id = userId;
                message.date = record.getInt("date");
                message.message = "";
                TLRPC.TL_messageActionGramTransfer action = new TLRPC.TL_messageActionGramTransfer();
                action.amount = record.getLong("amount");
                action.peer_address = record.getString("address");
                action.comment = record.getString("comment");
                action.transaction_id = "";
                message.action = action;
                messages.add(new MessageObject(account, message, false, true));
            }
        } catch (JSONException error) {
            FileLog.e(error);
        }
        return messages;
    }

    public static void showBlocked(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            BaseFragment fragment = LaunchActivity.getLastFragment();
            if (fragment != null && fragment.getCurrentAccount() == account && fragment.getParentActivity() != null) {
                BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error, LocaleController.getString(R.string.LocalProfilePaymentBlocked)).show();
            }
        });
    }

    public static boolean blocksRequest(int account, TLObject request) {
        if (!isEnabled(account)) {
            return false;
        }
        return request instanceof TLRPC.TL_payments_sendPaymentForm
                || request instanceof TL_stars.TL_payments_sendStarsForm
                || request instanceof TLRPC.TL_payments_getPaymentForm
                    && !(((TLRPC.TL_payments_getPaymentForm) request).invoice instanceof TLRPC.TL_inputInvoiceStarGiftResale)
                || request instanceof TLRPC.TL_messages_sendPaidReaction
                || request instanceof TLRPC.TL_messages_toggleSuggestedPostApproval
                || request instanceof TL_stars.TL_fulfillStarsSubscription
                || request instanceof TL_stars.TL_changeStarsSubscription
                || request instanceof TL_stars.convertStarGift
                || request instanceof TL_stars.transferStarGift
                || request instanceof TL_stars.upgradeStarGift
                || request instanceof TL_stars.craftStarGift
                || request instanceof TL_stars.withdrawStarGift
                || request instanceof TL_stars.depositStarGift
                || request instanceof TL_stars.deleteStarGift
                || request instanceof TL_stars.createStarGiftCollection
                || request instanceof TL_stars.updateStarGiftCollection
                || request instanceof TL_stars.reorderStarGiftCollections
                || request instanceof TL_stars.deleteStarGiftCollection
                || request instanceof TL_stars.saveStarGift
                || request instanceof TL_stars.displayStarGift
                || request instanceof TL_stars.toggleStarGiftsPinnedToTop
                || request instanceof TL_stars.updateStarGiftPrice
                || request instanceof TL_wallet.sendTransfer
                || request instanceof TL_wallet.tonConnectSubmitResponse
                || request instanceof TL_account.sendChangePhoneCode
                || request instanceof TL_account.changePhone
                || request instanceof TLRPC.TL_messages_sendMessage && ((TLRPC.TL_messages_sendMessage) request).allow_paid_stars > 0
                || request instanceof TLRPC.TL_messages_sendMedia && ((TLRPC.TL_messages_sendMedia) request).allow_paid_stars > 0
                || request instanceof TLRPC.TL_messages_sendMultiMedia && ((TLRPC.TL_messages_sendMultiMedia) request).allow_paid_stars > 0
                || request instanceof TLRPC.TL_messages_forwardMessages && ((TLRPC.TL_messages_forwardMessages) request).allow_paid_stars > 0
                || request instanceof TLRPC.TL_messages_sendInlineBotResult && ((TLRPC.TL_messages_sendInlineBotResult) request).allow_paid_stars > 0;
    }
}
