package org.telegram.ui.Stars;

import static org.telegram.ui.Stars.StarsController.findAttribute;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocalProfile;
import org.telegram.messenger.VisuGramSync;
import org.json.JSONObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Wallet.GramWallet;

import java.util.ArrayList;

public final class LocalGifts {
    private static final int FIRST_ID = Integer.MIN_VALUE + 1;
    private static final int END_ID = -2_000_000_000;
    private static final String SLUG_PREFIX = "local-";

    private LocalGifts() {
    }

    public static boolean isLocalId(long id) {
        return id >= FIRST_ID && id < END_ID;
    }

    public static boolean isLocal(TL_stars.SavedStarGift gift) {
        return gift != null && isLocalId(gift.saved_id) && isLocalId(gift.msg_id);
    }

    public static boolean isLocal(TL_stars.StarGift gift) {
        return gift instanceof TL_stars.TL_starGiftUnique && isLocalId(gift.id)
                && gift.slug != null && gift.slug.startsWith(SLUG_PREFIX);
    }

    public static boolean isLocal(MessageObject message) {
        return message != null && isLocalId(message.getId())
                && (message.messageOwner.action instanceof TLRPC.TL_messageActionStarGift
                || message.messageOwner.action instanceof TLRPC.TL_messageActionStarGiftUnique);
    }

    public static boolean hasGifts(int account, long dialogId) {
        return LocalProfile.isEnabled(account) && (!LocalProfile.dataPreferences(account).getString(giftsKey(dialogId), "").isEmpty()
                || !VisuGramSync.gifts(account, dialogId, false).isEmpty());
    }

    public static ArrayList<TL_stars.SavedStarGift> get(int account, long dialogId) {
        return combined(account, dialogId, false);
    }

    public static ArrayList<TL_stars.SavedStarGift> history(int account, long dialogId) {
        return combined(account, dialogId, true);
    }

    private static ArrayList<TL_stars.SavedStarGift> local(int account, long dialogId, boolean history) {
        return decode(LocalProfile.isEnabled(account) ? LocalProfile.dataPreferences(account)
                .getString(history ? historyKey(dialogId) : giftsKey(dialogId), "") : "");
    }

    private static ArrayList<TL_stars.SavedStarGift> combined(int account, long dialogId, boolean history) {
        final ArrayList<TL_stars.SavedStarGift> rows = local(account, dialogId, history);
        final ArrayList<TL_stars.SavedStarGift> remote = VisuGramSync.gifts(account, dialogId, history);
        if (!VisuGramSync.enabled(account)) return rows;
        final java.util.Map<String, JSONObject> pendingGifts = history ? java.util.Collections.emptyMap() : VisuGramSync.pendingGifts(account);
        if (!history && VisuGramSync.profileLoaded(account, dialogId)) {
            rows.removeIf(gift -> VisuGramSync.giftPublished(account, gift.saved_id)
                    && !pendingGifts.containsKey(VisuGramSync.giftKey(account, gift.saved_id)));
        }
        final java.util.HashSet<String> keys = new java.util.HashSet<>();
        for (TL_stars.SavedStarGift gift : rows) keys.add(VisuGramSync.giftKey(account, gift.saved_id));
        for (TL_stars.SavedStarGift gift : remote) {
            final String key = VisuGramSync.giftKey(account, gift.saved_id);
            final org.json.JSONObject pending = pendingGifts.get(key);
            if (pending != null) {
                final String kind = pending.optString("kind");
                if ("remove".equals(kind) || ("move".equals(kind) && pending.optLong("recipient") != dialogId)
                        || (pending.has("parts") && !key.equals(pending.optString("giftId")))) continue;
            }
            if (keys.add(key)) rows.add(gift);
        }
        return rows;
    }

    public static String syncWire(TL_stars.SavedStarGift gift) {
        final ArrayList<TL_stars.SavedStarGift> values = new ArrayList<>();
        values.add(gift);
        final TL_stars.SavedStarGift copy = decode(encode(values)).get(0);
        copy.from_id = null;
        copy.flags &= ~2;
        if (copy.name_hidden && copy.gift.attributes != null) {
            copy.gift.attributes.removeIf(attribute -> attribute instanceof TL_stars.starGiftAttributeOriginalDetails);
        }
        values.set(0, copy);
        return encode(values);
    }

    public static TL_stars.SavedStarGift readSyncGift(JSONObject record, int id) {
        final String data = record.optString("wire");
        if (data.isEmpty() || data.length() > 100000) return null;
        final ArrayList<TL_stars.SavedStarGift> matches = decode(data);
        if (matches.size() != 1) return null;
        final TL_stars.SavedStarGift gift = matches.get(0);
        gift.saved_id = gift.msg_id = id;
        gift.date = record.optInt("date", gift.date);
        final long sender = record.optLong("sender_id");
        if (sender > 0 && !gift.name_hidden) {
            final TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
            from.user_id = sender;
            gift.from_id = from;
            gift.flags |= 2;
        }
        if (record.has("owner_hidden")) gift.unsaved = record.optBoolean("owner_hidden");
        if (gift.gift instanceof TL_stars.TL_starGiftUnique) {
            final long recipient = record.optLong("recipient_id");
            if (recipient > 0) {
                final TLRPC.TL_peerUser owner = new TLRPC.TL_peerUser();
                owner.user_id = recipient;
                gift.gift.owner_id = owner;
                gift.gift.flags |= 1;
            }
            gift.gift.id = id;
            gift.gift.slug = SLUG_PREFIX + Integer.toUnsignedString(id);
        }
        return gift;
    }

    public static TL_stars.SavedStarGift findMessage(int account, long dialogId, int id) {
        for (TL_stars.SavedStarGift gift : history(account, dialogId)) {
            if (gift.msg_id == id) return gift;
        }
        return null;
    }

    private static ArrayList<TL_stars.SavedStarGift> decode(String encoded) {
        ArrayList<TL_stars.SavedStarGift> gifts = new ArrayList<>();
        if (encoded.isEmpty()) return gifts;
        for (String item : encoded.split("\n")) {
            try {
                SerializedData data = new SerializedData(Base64.decode(item, Base64.DEFAULT));
                TL_stars.SavedStarGift gift = TL_stars.SavedStarGift.TLdeserialize(data, data.readInt32(true), true);
                if (isLocal(gift)) {
                    gifts.add(gift);
                }
                data.cleanup();
            } catch (RuntimeException error) {
                FileLog.e(error);
            }
        }
        return gifts;
    }

    private static String giftsKey(long dialogId) {
        return "gifts_" + dialogId;
    }

    private static String historyKey(long dialogId) {
        return "gift_history_" + dialogId;
    }

    private static String encode(ArrayList<TL_stars.SavedStarGift> gifts) {
        ArrayList<String> items = new ArrayList<>();
        for (TL_stars.SavedStarGift gift : gifts) {
            SerializedData data = new SerializedData();
            gift.serializeToStream(data);
            items.add(Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP));
            data.cleanup();
        }
        return TextUtils.join("\n", items);
    }

    private static void refresh(int account, long dialogId) {
        StarsController.GiftsList list = StarsController.getInstance(account).getProfileGiftsList(dialogId, false);
        if (list != null) {
            list.refreshLocalGifts();
        }
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.starUserGiftsLoaded, dialogId, list);
    }

    public static TL_stars.SavedStarGift find(int account, long dialogId, long id) {
        for (TL_stars.SavedStarGift gift : get(account, dialogId)) {
            if (gift.saved_id == id || gift.msg_id == id || gift.gift instanceof TL_stars.TL_starGiftUnique && gift.gift.id == id) {
                return gift;
            }
        }
        return null;
    }

    public static void update(int account, long dialogId, TL_stars.SavedStarGift gift, boolean remove) {
        update(account, dialogId, gift, remove, 0);
    }

    public static void convert(int account, long dialogId, TL_stars.SavedStarGift gift) {
        if (gift != null && gift.convert_stars > 0) update(account, dialogId, gift, true, gift.convert_stars);
    }

    private static void update(int account, long dialogId, TL_stars.SavedStarGift gift, boolean remove, long starsDelta) {
        if (!LocalProfile.isEnabled(account) || !isLocal(gift)) return;
        ArrayList<TL_stars.SavedStarGift> gifts = local(account, dialogId, false);
        if (dialogId == UserConfig.getInstance(account).getClientUserId() && gift.saved_id >= VisuGramSync.FIRST_CLOUD_GIFT
                && gifts.stream().noneMatch(value -> value.saved_id == gift.saved_id)) {
            gifts.add(gift);
        }
        for (int i = 0; i < gifts.size(); i++) {
            if (gifts.get(i).saved_id == gift.saved_id) {
                if (remove) {
                    gifts.remove(i);
                } else {
                    gifts.set(i, gift);
                }
                SharedPreferences.Editor editor = LocalProfile.dataPreferences(account).edit().putString(giftsKey(dialogId), encode(gifts));
                if (starsDelta != 0) {
                    long stars = LocalProfile.stars(account);
                    if (starsDelta < -stars) return;
                    editor.putLong("stars", stars + Math.min(starsDelta, Long.MAX_VALUE - stars));
                }
                if (remove && dialogId == UserConfig.getInstance(account).getClientUserId()) {
                    final TLRPC.TL_emojiStatusCollectible status = profileStatus(account, dialogId);
                    if (status != null && status.collectible_id == gift.gift.id) {
                        editor.putLong("profile_gift", 0);
                        VisuGramSync.profileChanged(account, editor, VisuGramSync.WORN_GIFT);
                    }
                }
                VisuGramSync.spendLocally(account, editor, 0, -starsDelta);
                VisuGramSync.queueGift(account, editor, dialogId, gift, remove ? "remove" : "update",
                        0, Math.max(0, -starsDelta), Math.max(0, starsDelta));
                editor.apply();
                VisuGramSync.refresh(account);
                refresh(account, dialogId);
                NotificationCenter center = NotificationCenter.getInstance(account);
                center.postNotificationName(NotificationCenter.localProfileMessagesChanged, dialogId);
                if (starsDelta != 0) center.postNotificationName(NotificationCenter.starBalanceUpdated);
                return;
            }
        }
    }

    public static void reorderPinned(int account, long dialogId, ArrayList<TL_stars.SavedStarGift> pinned) {
        if (!LocalProfile.isEnabled(account)) return;
        ArrayList<TL_stars.SavedStarGift> inventory = local(account, dialogId, false);
        ArrayList<TL_stars.SavedStarGift> ordered = new ArrayList<>();
        final SharedPreferences.Editor editor = LocalProfile.dataPreferences(account).edit();
        for (TL_stars.SavedStarGift gift : pinned) {
            if (isLocal(gift)) {
                inventory.removeIf(value -> value.saved_id == gift.saved_id);
                VisuGramSync.queueGift(account, editor, dialogId, gift, "update", 0, 0, 0, null, ordered.size());
                ordered.add(gift);
            }
        }
        ordered.addAll(inventory);
        editor.putString(giftsKey(dialogId), encode(ordered)).apply();
        VisuGramSync.refresh(account);
        refresh(account, dialogId);
    }

    public static void selectTraits(Context context, Theme.ResourcesProvider resources, int account, TL_stars.StarGift base,
                                    Utilities.Callback<StarGiftPreviewSheet.Attributes> selected, Runnable failed) {
        loadTraits(account, base, attributes -> {
            if (!LocalProfile.isEnabled(account) || !hasAllTraits(attributes)) {
                failed.run();
                return;
            }
            new StarGiftPreviewSheet(context, resources, account, base.title, attributes, false)
                    .setSelectionAction(selected, failed)
                    .show();
        });
    }

    static boolean hasAllTraits(ArrayList<TL_stars.StarGiftAttribute> attributes) {
        return attributes != null && findAttribute(attributes, TL_stars.starGiftAttributeModel.class) != null
                && findAttribute(attributes, TL_stars.starGiftAttributePattern.class) != null
                && findAttribute(attributes, TL_stars.starGiftAttributeBackdrop.class) != null;
    }

    static void loadTraits(int account, TL_stars.StarGift base, Utilities.Callback<ArrayList<TL_stars.StarGiftAttribute>> loaded) {
        final TL_stars.getStarGiftUpgradeAttributes request = new TL_stars.getStarGiftUpgradeAttributes();
        request.gift_id = base instanceof TL_stars.TL_starGiftUnique ? base.gift_id : base.id;
        ConnectionsManager.getInstance(account).sendRequestTyped(request, AndroidUtilities::runOnUIThread, (result, error) -> {
            if (result != null && hasAllTraits(result.attributes)) {
                loaded.run(result.attributes);
            } else {
                StarsController.getInstance(account).getStarGiftPreview(request.gift_id,
                        preview -> loaded.run(preview == null ? null : preview.sample_attributes));
            }
        });
    }

    private static TL_stars.TL_starGiftUnique unique(TL_stars.StarGift source, TLRPC.Peer owner, int id,
                                                    StarGiftPreviewSheet.Attributes attributes) {
        TL_stars.TL_starGiftUnique gift = new TL_stars.TL_starGiftUnique();
        gift.id = id;
        gift.flags = 1;
        gift.owner_id = owner;
        gift.slug = SLUG_PREFIX + Integer.toUnsignedString(id);
        gift.gift_id = source instanceof TL_stars.TL_starGiftUnique ? source.gift_id : source.id;
        gift.title = source.title == null ? "" : source.title;
        gift.num = attributes == null ? source.num : id - FIRST_ID + 1;
        gift.availability_issued = Math.max(1, source.availability_issued);
        gift.availability_total = Math.max(gift.availability_issued, source.availability_total);
        gift.craft_chance_permille = source.craft_chance_permille > 0 ? source.craft_chance_permille : 250;
        gift.flags |= 1 << 16;
        if (attributes == null) {
            for (TL_stars.StarGiftAttribute attribute : source.attributes) {
                if (!(attribute instanceof TL_stars.starGiftAttributeOriginalDetails)) {
                    gift.attributes.add(attribute);
                }
            }
        } else {
            if (attributes.model != null) gift.attributes.add(attributes.model);
            if (attributes.pattern != null) gift.attributes.add(attributes.pattern);
            if (attributes.backdrop != null) gift.attributes.add(attributes.backdrop);
        }
        return gift;
    }

    public static TL_stars.SavedStarGift save(int account, long dialogId, TL_stars.StarGift source,
                                             TLRPC.TL_textWithEntities text, boolean anonymous,
                                             StarGiftPreviewSheet.Attributes attrs, long starsCost, long walletCost) {
        if (!LocalProfile.isEnabled(account) || dialogId == 0 || walletCost < 0 || starsCost < 0) return null;
        SharedPreferences prefs = LocalProfile.dataPreferences(account);
        int nextId = prefs.getInt("next_gift", FIRST_ID);
        final long balance = LocalProfile.balance(account);
        final long stars = LocalProfile.stars(account);
        if (!isLocalId(nextId) || nextId >= VisuGramSync.FIRST_CLOUD_GIFT || walletCost > balance || starsCost > stars) return null;

        TLRPC.Peer owner = MessagesController.getInstance(account).getPeer(dialogId);
        if (owner == null) return null;
        TL_stars.SavedStarGift gift = new TL_stars.TL_savedStarGift();
        gift.saved_id = gift.msg_id = nextId;
        gift.flags = 2 | 8 | 2048;
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = UserConfig.getInstance(account).getClientUserId();
        gift.from_id = from;
        gift.date = ConnectionsManager.getInstance(account).getCurrentTime();
        gift.name_hidden = anonymous;
        gift.gift = source instanceof TL_stars.TL_starGiftUnique || attrs != null ? unique(source, owner, nextId, attrs) : source;
        gift.can_upgrade = gift.gift instanceof TL_stars.TL_starGift && source.upgrade_stars > 0;
        gift.upgrade_stars = gift.can_upgrade ? source.upgrade_stars : 0;
        if (gift.upgrade_stars > 0) gift.flags |= 64;
        if (gift.gift instanceof TL_stars.TL_starGift && source.convert_stars > 0) {
            gift.convert_stars = source.convert_stars;
            gift.flags |= 16;
        }
        gift.message = text;
        if (gift.message != null) gift.flags |= 4;
        if (gift.gift instanceof TL_stars.TL_starGiftUnique) {
            gift.can_craft_at = gift.date;
            gift.flags |= 1 << 20;
        }

        ArrayList<TL_stars.SavedStarGift> gifts = local(account, dialogId, false);
        gifts.add(0, gift);
        ArrayList<TL_stars.SavedStarGift> events = local(account, dialogId, true);
        events.add(0, gift);
        final SharedPreferences.Editor editor = prefs.edit()
                .putString(giftsKey(dialogId), encode(gifts))
                .putString(historyKey(dialogId), encode(events))
                .putInt("next_gift", nextId + 1)
                .putLong("balance", prefs.getLong("balance", LocalProfile.INITIAL_BALANCE) - walletCost)
                .putLong("stars", stars - starsCost);
        VisuGramSync.spendLocally(account, editor, walletCost, starsCost);
        VisuGramSync.queueGift(account, editor, dialogId, gift, "new", walletCost, starsCost, 0);
        editor.apply();
        VisuGramSync.refresh(account);
        refresh(account, dialogId);
        NotificationCenter center = NotificationCenter.getInstance(account);
        center.postNotificationName(NotificationCenter.localProfileMessagesChanged, dialogId, gift.msg_id);
        if (starsCost > 0) center.postNotificationName(NotificationCenter.starBalanceUpdated);
        if (walletCost > 0) {
            center.postNotificationName(NotificationCenter.walletUpdate, GramWallet.getInstance(account));
        }
        return gift;
    }

    public static boolean upgrade(int account, long dialogId, TL_stars.SavedStarGift gift,
                                  StarGiftPreviewSheet.Attributes attributes, boolean keepOriginalDetails) {
        if (!LocalProfile.isEnabled(account) || !isLocal(gift) || !gift.can_upgrade) return false;
        final TL_stars.SavedStarGift stored = find(account, dialogId, gift.saved_id);
        if (stored == null || !(stored.gift instanceof TL_stars.TL_starGift)) return false;
        final TLRPC.Peer owner = MessagesController.getInstance(account).getPeer(dialogId);
        final long price = gift.upgrade_stars;
        if (owner == null || price <= 0 || price > LocalProfile.stars(account)) return false;
        gift.gift = unique(gift.gift, owner, gift.msg_id, attributes);
        if (keepOriginalDetails) {
            final TL_stars.starGiftAttributeOriginalDetails details = new TL_stars.starGiftAttributeOriginalDetails();
            details.recipient_id = owner;
            details.date = gift.date;
            if (!gift.name_hidden && gift.from_id != null) {
                details.flags |= 1;
                details.sender_id = gift.from_id;
            }
            if (gift.message != null) {
                details.flags |= 2;
                details.message = gift.message;
            }
            gift.gift.attributes.add(details);
        }
        gift.can_upgrade = false;
        gift.upgrade_stars = 0;
        gift.convert_stars = 0;
        gift.can_craft_at = ConnectionsManager.getInstance(account).getCurrentTime();
        gift.flags = (gift.flags & ~(16 | 64)) | 1 << 20;
        update(account, dialogId, gift, false, -price);
        return true;
    }

    public static TL_stars.SavedStarGift wornProfileGift(int account, long dialogId) {
        if (!LocalProfile.isEnabled(account)) return null;
        final boolean self = dialogId == UserConfig.getInstance(account).getClientUserId();
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        final long id = self ? prefs.getLong("profile_gift", 0) : 0;
        final boolean pending = self && (prefs.getInt("sync_profile_dirty", 0) & VisuGramSync.WORN_GIFT) != 0;
        if (!VisuGramSync.enabled(account) || pending) return id == 0 ? null : find(account, dialogId, id);
        final JSONObject profile = VisuGramSync.profile(account, dialogId);
        final String worn = self && prefs.contains("sync_remote_worn") ? prefs.getString("sync_remote_worn", "")
                : profile == null || profile.isNull("worn") ? "" : profile.optString("worn", "");
        if (worn.isEmpty()) return id == 0 ? null : find(account, dialogId, id);
        final TL_stars.SavedStarGift statusGift = VisuGramSync.wornGift(account, dialogId, worn);
        if (statusGift != null) return statusGift;
        for (TL_stars.SavedStarGift item : get(account, dialogId)) {
            if (worn.equals(VisuGramSync.giftKey(account, item.saved_id))) return item;
        }
        return null;
    }

    public static TLRPC.TL_emojiStatusCollectible profileStatus(int account, long dialogId) {
        final TL_stars.SavedStarGift gift = wornProfileGift(account, dialogId);
        if (gift == null || !(gift.gift instanceof TL_stars.TL_starGiftUnique)) return null;
        final TL_stars.starGiftAttributeModel model = findAttribute(gift.gift.attributes, TL_stars.starGiftAttributeModel.class);
        final TL_stars.starGiftAttributePattern pattern = findAttribute(gift.gift.attributes, TL_stars.starGiftAttributePattern.class);
        if (model != null) cacheStatusDocument(account, model.document);
        if (pattern != null) cacheStatusDocument(account, pattern.document);
        TLRPC.TL_emojiStatusCollectible status = MessagesController.emojiStatusCollectibleFromGift((TL_stars.TL_starGiftUnique) gift.gift);
        status.slug = gift.gift.slug;
        return status;
    }

    private static void cacheStatusDocument(int account, TLRPC.Document document) {
        if (document != null && org.telegram.ui.Components.AnimatedEmojiDrawable.findDocument(account, document.id) == null) {
            org.telegram.ui.Components.AnimatedEmojiDrawable.getDocumentFetcher(account).putDocument(document);
        }
    }

    public static void setProfileGift(int account, long id) {
        final SharedPreferences.Editor editor = LocalProfile.dataPreferences(account).edit().putLong("profile_gift", id);
        if (VisuGramSync.enabled(account)) {
            final long self = UserConfig.getInstance(account).getClientUserId();
            final TL_stars.SavedStarGift gift = id == 0 ? null : find(account, self, id);
            if (id != 0 && gift == null) return;
            editor.putString("sync_worn_choice", gift == null ? "" : VisuGramSync.giftKey(account, gift.saved_id));
        }
        VisuGramSync.profileChanged(account, editor, VisuGramSync.WORN_GIFT);
        editor.apply();
        VisuGramSync.refresh(account);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_EMOJI_STATUS);
    }

    public static boolean transfer(int account, long from, long to, TL_stars.SavedStarGift gift) {
        if (!LocalProfile.isEnabled(account) || !isLocal(gift) || !isLocal(gift.gift) || from == to || to == 0) return false;
        final ArrayList<TL_stars.SavedStarGift> oldGifts = local(account, from, false);
        if (!oldGifts.removeIf(value -> value.saved_id == gift.saved_id)
                && (from != UserConfig.getInstance(account).getClientUserId()
                    || gift.saved_id < VisuGramSync.FIRST_CLOUD_GIFT)) return false;
        final TLRPC.Peer recipient = MessagesController.getInstance(account).getPeer(to);
        if (recipient == null) return false;
        SharedPreferences prefs = LocalProfile.dataPreferences(account);
        int nextId = prefs.getInt("next_gift", FIRST_ID);
        if (!isLocalId(nextId)) return false;
        final SharedPreferences.Editor editor = prefs.edit();
        gift.gift.owner_id = recipient;
        gift.gift.resell_amount = null;
        gift.gift.resale_ton_only = false;
        gift.msg_id = nextId;
        gift.collection_id.clear();
        gift.pinned_to_top = false;
        gift.unsaved = false;
        gift.date = ConnectionsManager.getInstance(account).getCurrentTime();
        final ArrayList<TL_stars.SavedStarGift> newGifts = local(account, to, false);
        newGifts.add(0, gift);
        ArrayList<TL_stars.SavedStarGift> events = local(account, to, true);
        events.add(0, gift);
        editor.putString(giftsKey(from), encode(oldGifts))
                .putString(giftsKey(to), encode(newGifts))
                .putString(historyKey(to), encode(events))
                .putInt("next_gift", nextId + 1);
        VisuGramSync.queueGift(account, editor, to, gift, "move", 0, 0, 0);
        editor.apply();
        VisuGramSync.refresh(account);
        refresh(account, from);
        refresh(account, to);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, from);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, to, gift.msg_id);
        return true;
    }

    public static boolean canCraftPart(TL_stars.SavedStarGift saved, long collection, int now) {
        TL_stars.StarGift gift = saved.gift;
        return isLocal(saved) && isLocal(gift) && gift.gift_id == collection && !gift.burned
                && !gift.crafted && gift.resell_amount == null && saved.can_craft_at <= now;
    }

    public static void craft(int account, long dialogId, ArrayList<TL_stars.StarGift> parts, int chance,
                             Utilities.Callback<TL_stars.SavedStarGift> completed, Runnable failed) {
        if (!LocalProfile.isEnabled(account) || parts.isEmpty() || parts.size() > 4) {
            failed.run();
            return;
        }
        ArrayList<TL_stars.SavedStarGift> inventory = get(account, dialogId);
        ArrayList<TL_stars.SavedStarGift> selected = new ArrayList<>();
        final int now = ConnectionsManager.getInstance(account).getCurrentTime();
        long collection = parts.get(0).gift_id;
        for (TL_stars.StarGift part : parts) {
            TL_stars.SavedStarGift match = null;
            for (TL_stars.SavedStarGift candidate : inventory) {
                if (candidate.gift.id == part.id && canCraftPart(candidate, collection, now)) {
                    match = candidate;
                    break;
                }
            }
            if (match == null) {
                failed.run();
                return;
            }
            inventory.remove(match);
            selected.add(match);
        }
        final TLRPC.Peer owner = MessagesController.getInstance(account).getPeer(dialogId);
        final SharedPreferences prefs = LocalProfile.dataPreferences(account);
        final int nextId = prefs.getInt("next_gift", FIRST_ID);
        if (owner == null || !isLocalId(nextId)) {
            failed.run();
            return;
        }
        final SharedPreferences.Editor editor = prefs.edit();
        final ArrayList<TL_stars.SavedStarGift> remaining = local(account, dialogId, false);
        final org.json.JSONArray ingredients = new org.json.JSONArray();
        for (TL_stars.SavedStarGift part : selected) {
            ingredients.put(VisuGramSync.giftKey(account, part.saved_id));
            remaining.removeIf(gift -> gift.saved_id == part.saved_id);
        }
        if (Utilities.random.nextInt(1000) >= chance) {
            VisuGramSync.queueGift(account, editor, dialogId, null, "consume", 0, 0, 0, ingredients, null);
            editor.putString(giftsKey(dialogId), encode(remaining)).apply();
            VisuGramSync.refresh(account);
            refresh(account, dialogId);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, dialogId);
            completed.run(null);
            return;
        }
        TL_stars.SavedStarGift result = decode(encode(new ArrayList<>(selected.subList(0, 1)))).get(0);
        StarGiftPreviewSheet.Attributes attributes = new StarGiftPreviewSheet.Attributes(
                StarsController.findAttribute(parts.get(Utilities.random.nextInt(parts.size())).attributes, TL_stars.starGiftAttributeBackdrop.class),
                StarsController.findAttribute(parts.get(Utilities.random.nextInt(parts.size())).attributes, TL_stars.starGiftAttributePattern.class),
                StarsController.findAttribute(parts.get(Utilities.random.nextInt(parts.size())).attributes, TL_stars.starGiftAttributeModel.class));
        result.gift = unique(result.gift, owner, nextId, attributes);
        result.gift.crafted = true;
        result.saved_id = result.msg_id = nextId;
        result.date = ConnectionsManager.getInstance(account).getCurrentTime();
        result.can_craft_at = 0;
        result.flags &= ~(1 << 20);
        result.pinned_to_top = false;
        result.unsaved = false;
        remaining.add(0, result);
        ArrayList<TL_stars.SavedStarGift> events = local(account, dialogId, true);
        events.add(0, result);
        editor.putString(giftsKey(dialogId), encode(remaining))
                .putString(historyKey(dialogId), encode(events)).putInt("next_gift", nextId + 1);
        VisuGramSync.queueGift(account, editor, dialogId, result, "craft", 0, 0, 0, ingredients, null);
        editor.apply();
        VisuGramSync.refresh(account);
        refresh(account, dialogId);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.localProfileMessagesChanged, dialogId, result.msg_id);
        completed.run(result);
    }

    public static MessageObject asMessage(int account, long dialogId, TL_stars.SavedStarGift gift) {
        TLRPC.TL_messageService message = new TLRPC.TL_messageService();
        message.id = gift.msg_id;
        message.local_id = gift.msg_id;
        message.dialog_id = dialogId;
        message.from_id = gift.from_id;
        final long self = UserConfig.getInstance(account).getClientUserId();
        message.out = gift.from_id == null || gift.from_id.user_id == self;
        message.peer_id = MessagesController.getInstance(account).getPeer(!message.out && dialogId > 0 ? self : dialogId);
        message.date = gift.date;
        if (message.from_id != null) message.flags |= 256;
        message.message = "";
        if (gift.gift instanceof TL_stars.TL_starGiftUnique) {
            TLRPC.TL_messageActionStarGiftUnique action = new TLRPC.TL_messageActionStarGiftUnique();
            action.gift = gift.gift;
            action.peer = dialogId < 0 ? message.peer_id : null;
            action.from_id = gift.from_id;
            action.name_hidden = gift.name_hidden;
            action.message = gift.message;
            action.saved = !gift.unsaved;
            message.action = action;
        } else {
            TLRPC.TL_messageActionStarGift action = new TLRPC.TL_messageActionStarGift();
            action.gift = gift.gift;
            action.from_id = gift.from_id;
            action.to_id = message.peer_id;
            action.name_hidden = gift.name_hidden;
            action.message = gift.message;
            action.saved = !gift.unsaved;
            message.action = action;
        }
        final MessageObject result = new MessageObject(account, message, false, false);
        result.playedGiftAnimation = LocalProfile.dataPreferences(account).getBoolean("gift_played_" + gift.msg_id, false);
        return result;
    }
    public static void markAnimationPlayed(int account, int id) {
        LocalProfile.dataPreferences(account).edit().putBoolean("gift_played_" + id, true).apply();
    }
}
