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
    }

    public static String phone(int account, long userId) {
        if (!isEnabled(account)) return "";
        if (userId == UserConfig.getInstance(account).getClientUserId()) {
            return preferences(account).getString("phone", "");
        }
        final JSONObject profile = VisuGramSync.profile(account, userId);
        return profile == null ? "" : profile.optString("phone").replaceFirst("^\\+", "");
    }

    public static void setPhone(int account, String phone) {
        final SharedPreferences.Editor editor = preferences(account).edit().putString("phone", phone);
        VisuGramSync.profileChanged(account, editor, VisuGramSync.PHONE);
        editor.apply();
        VisuGramSync.refresh(account);
    }

    public static ArrayList<TLRPC.TL_username> usernames(int account) {
        return readUsernames(preferences(account).getString("usernames", "[]"));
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
                boolean duplicate = username.username.equalsIgnoreCase(user.username);
                for (TLRPC.TL_username existing : user.usernames) {
                    duplicate |= username.username.equalsIgnoreCase(existing.username);
                }
                if (!duplicate) {
                    result.add(username);
                }
            }
        }
        return result;
    }

    public static void setUsernames(int account, ArrayList<TLRPC.TL_username> usernames) {
        JSONArray array = new JSONArray();
        try {
            for (TLRPC.TL_username username : usernames) {
                array.put(new JSONObject().put("name", username.username).put("active", username.active));
            }
        } catch (JSONException error) {
            FileLog.e(error);
            return;
        }
        final SharedPreferences.Editor editor = preferences(account).edit().putString("usernames", array.toString());
        VisuGramSync.profileChanged(account, editor, VisuGramSync.USERNAMES);
        editor.apply();
        VisuGramSync.refresh(account);
    }

    public static long stars(int account) {
        return VisuGramSync.balance(account, true, preferences(account).getLong("stars", STARS));
    }

    public static long balance(int account) {
        return VisuGramSync.balance(account, false, Math.max(0, preferences(account).getLong("balance", INITIAL_BALANCE)));
    }

    public static long received(int account, long userId) {
        return VisuGramSync.received(account, userId, preferences(account).getLong("received_" + userId, 0));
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
        SharedPreferences prefs = preferences(account);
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
            VisuGramSync.queueLegacyTransfer(account, editor, id, userId, amount, comment, date);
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
            JSONArray history = new JSONArray(preferences(account).getString("wallet_transfers_" + userId, "[]"));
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

    public static void queueLegacyTransfers(int account) {
        final SharedPreferences prefs = preferences(account);
        for (String key : prefs.getAll().keySet()) {
            if (!key.startsWith("wallet_transfers_")) continue;
            try {
                final long peer = Long.parseLong(key.substring("wallet_transfers_".length()));
                final JSONArray rows = new JSONArray(prefs.getString(key, "[]"));
                for (int i = 0; i < rows.length(); i++) {
                    final JSONObject row = rows.getJSONObject(i);
                    final SharedPreferences.Editor editor = prefs.edit();
                    VisuGramSync.queueLegacyTransfer(account, editor, row.getInt("id"), peer,
                            row.getLong("amount"), row.optString("comment"), row.getInt("date"));
                    editor.apply();
                }
            } catch (RuntimeException | JSONException error) {
                FileLog.e(error);
            }
        }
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
