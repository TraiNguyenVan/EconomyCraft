package com.reazip.economycraft.util;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Searches plain items, enchanted books (every registered enchantment and level), and potions /
 * tipped arrows (every registered potion variant) by plain text query.
 */
public final class ItemCatalogSearch {
    private static final Item[] POTION_BASE_ITEMS = {
            Items.POTION,
            Items.SPLASH_POTION,
            Items.LINGERING_POTION,
            Items.TIPPED_ARROW
    };

    private ItemCatalogSearch() {}

    public static void search(HolderLookup.Provider registryAccess, String query,
                              @Nullable Predicate<ItemStack> filter,
                              List<ItemPickerUi.Choice> out, int maxResults) {
        if (query == null || query.isBlank() || out.size() >= maxResults) return;
        String needle = query.trim().toLowerCase(Locale.ROOT);

        searchPlainItems(needle, filter, out, maxResults);
        if (out.size() >= maxResults) return;

        searchEnchantedBooks(registryAccess, needle, filter, out, maxResults);
        if (out.size() >= maxResults) return;

        searchPotions(needle, filter, out, maxResults);
    }

    private static void searchPlainItems(String needle, @Nullable Predicate<ItemStack> filter,
                                         List<ItemPickerUi.Choice> out, int maxResults) {
        for (Item item : ItemsCompat.allItems()) {
            if (out.size() >= maxResults) return;
            ItemStack stack = new ItemStack(item);
            String path = pathOf(BuiltInRegistries.ITEM.getKey(item));
            if (!matchesNameOrPath(stack.getHoverName().getString(), path, needle)) continue;
            addIfEligible(out, stack, filter);
        }
    }

    private static void searchEnchantedBooks(HolderLookup.Provider registryAccess, String needle,
                                             @Nullable Predicate<ItemStack> filter,
                                             List<ItemPickerUi.Choice> out, int maxResults) {
        Optional<? extends HolderLookup.RegistryLookup<Enchantment>> lookup =
                registryAccess.lookup(Registries.ENCHANTMENT);
        if (lookup.isEmpty()) return;

        List<Holder.Reference<Enchantment>> enchantments = new ArrayList<>();
        lookup.get().listElements().forEach(enchantments::add);
        enchantments.sort(Comparator.comparing(
                holder -> holder.value().description().getString().toLowerCase(Locale.ROOT)));

        for (Holder.Reference<Enchantment> holder : enchantments) {
            Enchantment enchantment = holder.value();
            String description = enchantment.description().getString().toLowerCase(Locale.ROOT);
            String path = holder.key().identifier().getPath().toLowerCase(Locale.ROOT);
            String pathSpaced = path.replace('_', ' ');
            int maxLevel = Math.max(1, enchantment.getMaxLevel());

            for (int level = 1; level <= maxLevel; level++) {
                if (out.size() >= maxResults) return;
                String roman = toRoman(level);
                String arabicWithSpace = " " + level;
                String romanWithSpace = " " + roman;
                boolean matches = description.contains(needle)
                        || (description + arabicWithSpace).contains(needle)
                        || (description + romanWithSpace).contains(needle)
                        || (path + arabicWithSpace).contains(needle)
                        || (pathSpaced + arabicWithSpace).contains(needle)
                        || (pathSpaced + romanWithSpace).contains(needle);
                if (!matches) continue;

                ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
                ItemEnchantments.Mutable mutable = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
                mutable.set(holder, level);
                book.set(DataComponents.STORED_ENCHANTMENTS, mutable.toImmutable());
                addIfEligible(out, book, filter);
            }
        }
    }

    private static void searchPotions(String needle, @Nullable Predicate<ItemStack> filter,
                                      List<ItemPickerUi.Choice> out, int maxResults) {
        List<Holder.Reference<Potion>> potions = BuiltInRegistries.POTION.listElements().toList();
        for (Item baseItem : POTION_BASE_ITEMS) {
            for (Holder.Reference<Potion> holder : potions) {
                if (out.size() >= maxResults) return;
                ItemStack stack = PotionContents.createItemStack(baseItem, holder);
                String path = holder.key().identifier().getPath();
                if (!matchesNameOrPath(stack.getHoverName().getString(), path, needle)) continue;
                addIfEligible(out, stack, filter);
            }
        }
    }

    private static String toRoman(int level) {
        return switch (level) {
            case 1 -> "i";
            case 2 -> "ii";
            case 3 -> "iii";
            case 4 -> "iv";
            case 5 -> "v";
            case 6 -> "vi";
            case 7 -> "vii";
            case 8 -> "viii";
            case 9 -> "ix";
            case 10 -> "x";
            default -> String.valueOf(level);
        };
    }

    private static boolean matchesNameOrPath(String hoverName, @Nullable String path, String needle) {
        if (hoverName.toLowerCase(Locale.ROOT).contains(needle)) return true;
        if (path == null || path.isEmpty()) return false;
        String lowerPath = path.toLowerCase(Locale.ROOT);
        return lowerPath.contains(needle) || lowerPath.replace('_', ' ').contains(needle);
    }

    private static @Nullable String pathOf(@Nullable Object key) {
        if (key == null) return null;
        IdentifierCompat.Id id = IdentifierCompat.wrap(key);
        return id != null ? id.path() : null;
    }

    private static void addIfEligible(List<ItemPickerUi.Choice> out, ItemStack stack,
                                      @Nullable Predicate<ItemStack> filter) {
        if (filter != null && !filter.test(stack)) return;
        for (ItemPickerUi.Choice existing : out) {
            if (ItemStack.isSameItemSameComponents(existing.prototype(), stack)) return;
        }
        out.add(new ItemPickerUi.Choice(stack, 0));
    }
}
