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
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localGiftsChanged, 0L);
        org.telegram.ui.Stars.StarsController.getInstance(account).refreshLocalGiftLists();
    }

    public static String phone(int account, long userId) {
        return isEnabled(account) && userId == UserConfig.getInstance(account).getClientUserId()
                ? preferences(account).getString("phone", "") : "";
    }

    public static void setPhone(int account, String phone) {
        preferences(account).edit().putString("phone", phone).apply();
    }

    public static ArrayList<TLRPC.TL_username> usernames(int account) {
        ArrayList<TLRPC.TL_username> result = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(preferences(account).getString("usernames", "[]"));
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
        if (user.id == UserConfig.getInstance(account).getClientUserId() && isEnabled(account)) {
            for (TLRPC.TL_username username : usernames(account)) {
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
        preferences(account).edit().putString("usernames", array.toString()).apply();
    }

    public static long stars(int account) {
        return preferences(account).getLong("stars", STARS);
    }

    public static long balance(int account) {
        return preferences(account).getLong("balance", INITIAL_BALANCE);
    }

    public static long received(int account, long userId) {
        return preferences(account).getLong("received_" + userId, 0);
    }

    public static synchronized boolean transfer(int account, long userId, long amount) {
        if (!isEnabled(account) || userId <= 0 || userId == UserConfig.getInstance(account).getClientUserId() || amount <= 0) {
            return false;
        }
        long balance = balance(account);
        long received = received(account, userId);
        if (amount > balance || received > Long.MAX_VALUE - amount) {
            return false;
        }
        preferences(account).edit()
                .putLong("balance", balance - amount)
                .putLong("received_" + userId, received + amount)
                .apply();
        return true;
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
