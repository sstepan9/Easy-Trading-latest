package com.easytrading.paper.data;

import com.easytrading.paper.util.Items;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Write-ahead journal for a listing purchase that changes market, economy and
 * delivery files. A single JSON write is atomic; these three files are not.
 */
public final class MarketTransactionJournal {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String PREPARED = "PREPARED";
    private static final String COMMITTED = "COMMITTED";

    private final Path file;
    private final Logger logger;
    private PendingListingPurchase pending;
    private boolean loadFailed;

    public MarketTransactionJournal(Path dataFolder, Logger logger) {
        this.file = dataFolder.resolve("market-transaction.json");
        this.logger = Objects.requireNonNull(logger, "logger");
        load();
    }

    public synchronized boolean beginListingPurchase(MarketData.Listing listing, UUID buyer,
                                                     long buyerBalanceBefore, long sellerBalanceBefore,
                                                     long totalSalesBefore) {
        if (pending != null || loadFailed || listing == null || buyer == null || listing.seller == null || listing.stack == null) {
            return false;
        }
        try {
            pending = new PendingListingPurchase(
                    UUID.randomUUID().toString(), PREPARED, listing.id, buyer, listing.seller,
                    buyerBalanceBefore, sellerBalanceBefore, listing.price, listing.createdAt,
                    listing.promoted, totalSalesBefore,
                    Base64.getEncoder().encodeToString(Items.serialize(listing.stack)));
            if (!writePending()) {
                pending = null;
                return false;
            }
            return true;
        } catch (RuntimeException serializationFailure) {
            pending = null;
            logger.warning("Could not journal market purchase: " + serializationFailure.getMessage());
            return false;
        }
    }

    /** Mark market/economy state durable before the buyer's item is queued. */
    public synchronized boolean markCommitted() {
        if (pending == null || !PREPARED.equals(pending.state)) {
            return false;
        }
        PendingListingPurchase prepared = pending;
        pending = prepared.withState(COMMITTED);
        if (writePending()) return true;
        pending = prepared;
        return false;
    }

    /** Remove the journal only after the item delivery has been durably queued. */
    public synchronized boolean complete() {
        try {
            Files.deleteIfExists(file);
            pending = null;
            return true;
        } catch (IOException failure) {
            logger.warning("Could not clear market transaction journal: " + failure.getMessage());
            return false;
        }
    }

    /**
     * Restores a pre-commit transaction, or completes a committed transaction
     * by queuing its item. This runs before players can interact with the GUI.
     */
    public synchronized boolean recover(EconomyData economy, MarketData market, MarketDeliveryData deliveries) {
        PendingListingPurchase entry = pending;
        if (entry == null) {
            return !loadFailed;
        }
        ItemStack stack;
        try {
            stack = Items.deserialize(Base64.getDecoder().decode(entry.itemBytes));
        } catch (RuntimeException decodeFailure) {
            logger.severe("Cannot recover market transaction " + entry.id + ": " + decodeFailure.getMessage());
            return false;
        }

        if (COMMITTED.equals(entry.state)) {
            if (queueCommittedDelivery(entry, stack, deliveries)) {
                logger.warning("Recovered committed market purchase " + entry.id + " into the delivery queue.");
                return complete();
            }
            return false;
        }

        // A crash before COMMITTED may have persisted either one of the two
        // files. Restore the exact pre-transaction balance snapshot and the
        // listing before allowing any new market action.
        economy.set(entry.buyer, entry.buyerBalanceBefore);
        economy.set(entry.seller, entry.sellerBalanceBefore);
        market.restoreTotalSales(entry.totalSalesBefore);
        Optional<MarketData.Listing> existing = market.getListing(entry.listingId);
        if (existing.isEmpty()) {
            market.putBack(new MarketData.Listing(entry.listingId, entry.seller, stack, entry.price,
                    entry.createdAt, entry.promoted));
        }
        boolean economySaved = economy.save();
        boolean marketSaved = market.save();
        if (economySaved && marketSaved) {
            logger.warning("Rolled back unfinished market purchase " + entry.id + ".");
            return complete();
        }
        return false;
    }

    /** Queue the purchased stack with an idempotency marker after COMMITTED. */
    public synchronized boolean queueCommittedDelivery(MarketDeliveryData deliveries) {
        PendingListingPurchase entry = pending;
        if (entry == null || !COMMITTED.equals(entry.state)) {
            return false;
        }
        try {
            ItemStack stack = Items.deserialize(Base64.getDecoder().decode(entry.itemBytes));
            return queueCommittedDelivery(entry, stack, deliveries);
        } catch (RuntimeException decodeFailure) {
            logger.severe("Cannot queue committed market purchase " + entry.id + ": " + decodeFailure.getMessage());
            return false;
        }
    }

    private boolean queueCommittedDelivery(PendingListingPurchase entry, ItemStack stack,
                                           MarketDeliveryData deliveries) {
        deliveries.addOnce(entry.id, entry.buyer, stack);
        return deliveries.save();
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            String state = root.get("state").getAsString();
            if (!PREPARED.equals(state) && !COMMITTED.equals(state)) {
                throw new IllegalArgumentException("Unknown transaction state");
            }
            pending = new PendingListingPurchase(
                    root.get("id").getAsString(), state, root.get("listingId").getAsInt(),
                    UUID.fromString(root.get("buyer").getAsString()), UUID.fromString(root.get("seller").getAsString()),
                    root.get("buyerBalanceBefore").getAsLong(), root.get("sellerBalanceBefore").getAsLong(),
                    root.get("price").getAsLong(), root.get("createdAt").getAsLong(),
                    root.has("promoted") && root.get("promoted").getAsBoolean(),
                    root.has("totalSalesBefore") ? root.get("totalSalesBefore").getAsLong() : 0L,
                    root.get("itemBytes").getAsString());
        } catch (Exception failure) {
            pending = null;
            loadFailed = true;
            DataFileUtil.backupCorrupted(file, logger, failure);
        }
    }

    private boolean writePending() {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("id", pending.id);
            root.addProperty("state", pending.state);
            root.addProperty("listingId", pending.listingId);
            root.addProperty("buyer", pending.buyer.toString());
            root.addProperty("seller", pending.seller.toString());
            root.addProperty("buyerBalanceBefore", pending.buyerBalanceBefore);
            root.addProperty("sellerBalanceBefore", pending.sellerBalanceBefore);
            root.addProperty("price", pending.price);
            root.addProperty("createdAt", pending.createdAt);
            root.addProperty("promoted", pending.promoted);
            root.addProperty("totalSalesBefore", pending.totalSalesBefore);
            root.addProperty("itemBytes", pending.itemBytes);
            DataFileUtil.writeStringAtomic(file, GSON.toJson(root));
            return true;
        } catch (IOException | RuntimeException failure) {
            logger.warning("Could not persist market transaction journal: " + failure.getMessage());
            return false;
        }
    }

    private record PendingListingPurchase(String id, String state, int listingId, UUID buyer, UUID seller,
                                          long buyerBalanceBefore, long sellerBalanceBefore, long price,
                                          long createdAt, boolean promoted, long totalSalesBefore, String itemBytes) {
        private PendingListingPurchase withState(String nextState) {
            return new PendingListingPurchase(id, nextState, listingId, buyer, seller, buyerBalanceBefore,
                    sellerBalanceBefore, price, createdAt, promoted, totalSalesBefore, itemBytes);
        }
    }
}
