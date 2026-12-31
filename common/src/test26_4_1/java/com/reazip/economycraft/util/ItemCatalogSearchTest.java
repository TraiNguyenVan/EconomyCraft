package com.reazip.economycraft.util;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItemCatalogSearchTest {
    private static HolderLookup.Provider registryAccess;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        registryAccess = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(registryAccess)
                .forEach(components -> components.apply());
    }

    private static ItemStack enchantedBook(net.minecraft.resources.ResourceKey<Enchantment> key, int level) {
        Holder<Enchantment> holder = registryAccess.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(key);
        ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
        ItemEnchantments.Mutable mutable = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        mutable.set(holder, level);
        book.set(DataComponents.STORED_ENCHANTMENTS, mutable.toImmutable());
        return book;
    }

    @Test
    void searchingUnbreakingReturnsAllThreeBooksMatchingVanillaComponents() {
        List<ItemPickerUi.Choice> results = new ArrayList<>();
        ItemCatalogSearch.search(registryAccess, "unbreaking", null, results, 450);

        for (int level = 1; level <= 3; level++) {
            ItemStack expected = enchantedBook(Enchantments.UNBREAKING, level);
            boolean found = results.stream()
                    .anyMatch(c -> ItemStack.isSameItemSameComponents(c.prototype(), expected));
            assertTrue(found, "Expected Unbreaking " + level + " enchanted book in search results");
        }
    }

    @Test
    void searchingUnbreakingLevelNarrowsToUnbreakingThree() {
        ItemStack expected = enchantedBook(Enchantments.UNBREAKING, 3);

        List<ItemPickerUi.Choice> arabic = new ArrayList<>();
        ItemCatalogSearch.search(registryAccess, "unbreaking 3", null, arabic, 450);
        assertTrue(arabic.stream().anyMatch(c -> ItemStack.isSameItemSameComponents(c.prototype(), expected)));
        assertFalse(arabic.stream().anyMatch(c -> ItemStack.isSameItemSameComponents(c.prototype(),
                enchantedBook(Enchantments.UNBREAKING, 1))));

        List<ItemPickerUi.Choice> roman = new ArrayList<>();
        ItemCatalogSearch.search(registryAccess, "unbreaking iii", null, roman, 450);
        assertTrue(roman.stream().anyMatch(c -> ItemStack.isSameItemSameComponents(c.prototype(), expected)));
        assertFalse(roman.stream().anyMatch(c -> ItemStack.isSameItemSameComponents(c.prototype(),
                enchantedBook(Enchantments.UNBREAKING, 2))));
    }

    @Test
    void searchingSwiftnessReturnsPotionsAndTippedArrow() {
        List<ItemPickerUi.Choice> results = new ArrayList<>();
        ItemCatalogSearch.search(registryAccess, "swiftness", null, results, 450);

        for (var baseItem : List.of(Items.POTION, Items.SPLASH_POTION, Items.LINGERING_POTION, Items.TIPPED_ARROW)) {
            ItemStack expected = PotionContents.createItemStack(baseItem, Potions.SWIFTNESS);
            boolean found = results.stream()
                    .anyMatch(c -> ItemStack.isSameItemSameComponents(c.prototype(), expected));
            assertTrue(found, "Expected " + baseItem + " of Swiftness in search results");
        }
    }

    @Test
    void searchingDiamondReturnsStandardItemsWithoutDuplicates() {
        List<ItemPickerUi.Choice> results = new ArrayList<>();
        ItemStack existing = new ItemStack(Items.DIAMOND);
        results.add(new ItemPickerUi.Choice(existing, 12));

        ItemCatalogSearch.search(registryAccess, "diamond", null, results, 450);

        long diamondMatches = results.stream()
                .filter(c -> ItemStack.isSameItemSameComponents(c.prototype(), existing))
                .count();
        assertEquals(1, diamondMatches, "Pre-populated diamond should not be duplicated");
        assertTrue(results.stream().anyMatch(c -> c.prototype().is(Items.DIAMOND_PICKAXE)));
    }

    @Test
    void respectsFilterAndMaxResultsCap() {
        List<ItemPickerUi.Choice> capped = new ArrayList<>();
        ItemCatalogSearch.search(registryAccess, "a", null, capped, 5);
        assertEquals(5, capped.size());

        List<ItemPickerUi.Choice> booksOnly = new ArrayList<>();
        ItemCatalogSearch.search(registryAccess, "unbreaking",
                stack -> stack.is(Items.ENCHANTED_BOOK), booksOnly, 450);
        assertFalse(booksOnly.isEmpty());
        assertTrue(booksOnly.stream().allMatch(c -> c.prototype().is(Items.ENCHANTED_BOOK)));
    }
}
