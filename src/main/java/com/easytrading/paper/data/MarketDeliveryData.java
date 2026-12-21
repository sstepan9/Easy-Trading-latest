package com.easytrading.paper.data;

import com.easytrading.paper.util.Items;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Pending market deliveries for purchase orders.
 */
public class MarketDeliveryData {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final Map<UUID, List<ItemStack>> deliveries = new HashMap<>();
    private final Set<String> transactionIds = new HashSet<>();
    private final Path file;
    private final Logger logger;
    private boolean loadFailed;

    public MarketDeliveryData(Path dataFolder) {
        this(dataFolder, Logger.getLogger(MarketDeliveryData.class.getName()));
    }

    public MarketDeliveryData(Path dataFolder, Logger logger) {
        this.file = dataFolder.resolve("market-deliveries.json");
        this.logger = Objects.requireNonNull(logger, "logger");
        load();
    }

    public synchronized void add(UUID playerId, ItemStack stack) {
        if (playerId == null || !isValidStack(stack)) {
            return;
        }
        List<ItemStack> items = deliveries.computeIfAbsent(playerId, ignored -> new ArrayList<>());
        for (ItemStack split : splitStack(stack)) {
            items.add(split);
        }
    }

    /** Adds an item at most once for a durable cross-file transaction ID. */
    public synchronized boolean addOnce(String transactionId, UUID playerId, ItemStack stack) {
        if (transactionId == null || transactionId.isBlank() || transactionIds.contains(transactionId)) {
            return false;
        }
        if (playerId == null || !isValidStack(stack)) {
            return false;
        }
        add(playerId, stack);
        transactionIds.add(transactionId);
        // Keep the marker set bounded while retaining plenty of crash-recovery history.
        while (transactionIds.size() > 10_000) {
            Iterator<String> iterator = transactionIds.iterator();
            iterator.next();
            iterator.remove();
        }
        return true;
    }

    public synchronized List<ItemStack> get(UUID playerId) {
        List<ItemStack> items = deliveries.get(playerId);
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<ItemStack> copy = new ArrayList<>(items.size());
        for (ItemStack item : items) {
            copy.add(item.clone());
        }
        return copy;
    }

    public synchronized void set(UUID playerId, List<ItemStack> items) {
        if (playerId == null) {
            return;
        }
        if (items == null || items.isEmpty()) {
            deliveries.remove(playerId);
            return;
        }
        List<ItemStack> copy = new ArrayList<>(items.size());
        for (ItemStack item : items) {
            if (!isValidStack(item)) {
                continue;
            }
            copy.add(item.clone());
        }
        if (copy.isEmpty()) {
            deliveries.remove(playerId);
        } else {
            deliveries.put(playerId, copy);
        }
    }

    public synchronized boolean has(UUID playerId) {
        List<ItemStack> items = deliveries.get(playerId);
        return items != null && !items.isEmpty();
    }

    /** Removes one queued stack equal to {@code stack}; used to roll back a failed commit. */
    public synchronized boolean removeOne(UUID playerId, ItemStack stack) {
        if (playerId == null || !isValidStack(stack)) return false;
        List<ItemStack> items = deliveries.get(playerId);
        if (items == null) return false;
        for (int i = 0; i < items.size(); i++) {
            ItemStack queued = items.get(i);
            if (queued.isSimilar(stack) && queued.getAmount() == stack.getAmount()) {
                items.remove(i);
                if (items.isEmpty()) deliveries.remove(playerId);
                return true;
            }
        }
        return false;
    }

    public synchronized void load() {
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            Map<UUID, List<ItemStack>> loaded = new HashMap<>();
            Set<String> loadedTransactionIds = new HashSet<>();
            boolean corruptEntry = false;
            if (root.has("__transactions") && root.get("__transactions").isJsonArray()) {
                for (JsonElement transaction : root.getAsJsonArray("__transactions")) {
                    if (transaction.isJsonPrimitive()) {
                        loadedTransactionIds.add(transaction.getAsString());
                    }
                }
            }
            for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                UUID playerId;
                try {
                    playerId = UUID.fromString(entry.getKey());
                } catch (IllegalArgumentException ignored) {
                    continue;
                }

                JsonArray array = entry.getValue().getAsJsonArray();
                List<ItemStack> items = new ArrayList<>();
                for (JsonElement element : array) {
                    JsonObject obj = element.getAsJsonObject();
                    if (!obj.has("itemBytes")) {
                        continue;
                    }
                    try {
                        byte[] bytes = Base64.getDecoder().decode(obj.get("itemBytes").getAsString());
                        ItemStack decoded = Items.deserialize(bytes);
                        if (isValidStack(decoded)) {
                            items.add(decoded);
                        }
                    } catch (Exception ignored) {
                        // Keep valid entries available, but preserve the
                        // source file before a later save drops this entry.
                        corruptEntry = true;
                    }
                }
                if (!items.isEmpty()) {
                    loaded.put(playerId, items);
                }
            }
            deliveries.clear();
            deliveries.putAll(loaded);
            transactionIds.clear();
            transactionIds.addAll(loadedTransactionIds);
            if (corruptEntry) {
                loadFailed = true;
                DataFileUtil.backupCorrupted(file, logger,
                        new IllegalArgumentException("one or more delivery entries could not be decoded"));
            }
        } catch (Exception e) {
            // Do not allow onDisable()/autosave to silently replace a damaged
            // delivery queue with an empty file. Keep a recoverable copy first.
            deliveries.clear();
            loadFailed = true;
            DataFileUtil.backupCorrupted(file, logger, e);
        }
    }

    /** A corrupt delivery queue must never be replaced with an empty queue. */
    public synchronized boolean hasLoadFailure() {
        return loadFailed;
    }

    public synchronized boolean save() {
        try {
            Files.createDirectories(file.getParent());
            JsonObject root = new JsonObject();
            for (Map.Entry<UUID, List<ItemStack>> entry : deliveries.entrySet()) {
                JsonArray array = new JsonArray();
                for (ItemStack item : entry.getValue()) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("itemBytes", Base64.getEncoder().encodeToString(Items.serialize(item)));
                    array.add(obj);
                }
                root.add(entry.getKey().toString(), array);
            }
            JsonArray transactionArray = new JsonArray();
            for (String transactionId : transactionIds) {
                transactionArray.add(transactionId);
            }
            root.add("__transactions", transactionArray);
            DataFileUtil.writeStringAtomic(file, GSON.toJson(root));
            return true;
        } catch (IOException | RuntimeException e) {
            logger.warning("Could not save market deliveries: " + e.getMessage());
            return false;
        }
    }

    private static List<ItemStack> splitStack(ItemStack stack) {
        List<ItemStack> split = new ArrayList<>();
        int remaining = stack.getAmount();
        int maxStack = Math.max(1, stack.getMaxStackSize());
        while (remaining > 0) {
            int nextAmount = Math.min(maxStack, remaining);
            ItemStack next = stack.clone();
            next.setAmount(nextAmount);
            split.add(next);
            remaining -= nextAmount;
        }
        return split;
    }

    private static boolean isValidStack(ItemStack stack) {
        // Purchase orders and trade payouts may contain more than one
        // vanilla stack; splitStack() normalizes them before persistence.
        return stack != null && !stack.getType().isAir() && stack.getAmount() > 0;
    }
}


