package com.reazip.economycraft.orders;

import com.reazip.economycraft.EconomyCraft;
import com.reazip.economycraft.EconomyConfig;
import com.reazip.economycraft.EconomyManager;
import com.reazip.economycraft.HubUi;
import com.reazip.economycraft.SellService;
import com.reazip.economycraft.negotiation.NegotiationEvents;
import com.reazip.economycraft.negotiation.NegotiationStore;
import com.reazip.economycraft.quests.QuestManager;
import com.reazip.economycraft.tax.TaxPolicy;
import com.reazip.economycraft.util.ClickKind;
import com.reazip.economycraft.util.CompatMenu;
import com.reazip.economycraft.util.ContainerPreviewUi;
import com.reazip.economycraft.util.EconomyPermissions;
import com.reazip.economycraft.util.EconomyPermissions.Nodes;
import com.reazip.economycraft.util.EconomySounds;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.util.DeliveryLedger;
import com.reazip.economycraft.util.ExpirationUtil;
import com.reazip.economycraft.util.IdentityCompat;
import com.reazip.economycraft.util.ItemPickerUi;
import com.reazip.economycraft.util.ItemsCompat;
import com.reazip.economycraft.util.MenuUiSupport;
import com.reazip.economycraft.util.NumberInputUi;
import com.reazip.economycraft.util.SortMode;
import com.reazip.economycraft.util.TextInputUi;
import org.slf4j.Logger;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.Slot.Section;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class OrdersUi {
    private OrdersUi() {}

    /** Deliverer-side "Offer a price" button in the fulfill-confirm row. */
    private static final int OFFER_SLOT = 0;
    /** Requester-side buttons in the remove-confirm row. */
    private static final int EDIT_PRICE_SLOT = 0;
    private static final int EDIT_DESC_SLOT = 1;
    private static final int OFFERS_SLOT = 8;

    public static void open(ServerPlayer player, EconomyManager eco) {
        open(player, eco, 0, null, SortMode.DEFAULT, false);
    }

    public static void openQuestBoard(ServerPlayer player, EconomyManager eco) {
        open(player, eco, 0, null, SortMode.DEFAULT, false, true);
    }

    public static void openSearch(ServerPlayer player, EconomyManager eco, String query) {
        open(player, eco, 0, query, SortMode.DEFAULT, false);
    }

    private static void open(ServerPlayer player, EconomyManager eco, int page, @Nullable String query,
                             SortMode sort, boolean mineOnly) {
        open(player, eco, page, query, sort, mineOnly, false);
    }

    private static void open(ServerPlayer player, EconomyManager eco, int page, @Nullable String query,
                             SortMode sort, boolean mineOnly, boolean questBoard) {
        if (!MenuUiSupport.checkOrDeny(player, EconomyPermissions.checkCommand(player, Nodes.COMMAND_ORDERS))) return;
        MenuUiSupport.openMenu(player, questBoard ? "Quest Board" : "Orders", (id, inv) ->
                new RequestMenu(id, inv, eco.getOrders(), eco, player, page, query, sort, mineOnly, questBoard));
    }

    public static void openClaims(ServerPlayer player, EconomyManager eco) {
        openClaims(player, eco, 0);
    }

    private static void openClaims(ServerPlayer player, EconomyManager eco, int page) {
        if (!MenuUiSupport.checkOrDeny(player, EconomyPermissions.checkCommand(player, Nodes.COMMAND_DELIVERIES))) return;
        MenuUiSupport.openMenu(player, "Deliveries", (id, inv) -> new ClaimMenu(id, inv, eco, player.getUUID(), page));
    }

    private static Component createRewardLore(String label, long reward, long tax) {
        StringBuilder value = new StringBuilder(EconomyCraft.formatMoney(reward));
        if (tax > 0) {
            value.append(" (-").append(EconomyCraft.formatMoney(tax)).append(" tax)");
        }
        return MenuUiSupport.labeledValue(label, value.toString(), MenuUiSupport.LABEL_PRIMARY_COLOR);
    }

    private static Component createRewardLore(long reward, long tax) {
        return createRewardLore("Reward", reward, tax);
    }

    private static long orderTax(@Nullable EconomyManager eco, @Nullable UUID payer,
                                 @Nullable UUID requester, long base) {
        return TaxPolicy.previewOrder(base, payer, requester, eco).amount();
    }

    private static void addRewardLore(List<Component> lore, long reward, int amount,
                                      @Nullable EconomyManager eco, @Nullable UUID payer,
                                      @Nullable UUID requester) {
        lore.add(createRewardLore("Estimated reward", reward, orderTax(eco, payer, requester, reward)));
        lore.add(MenuUiSupport.hint("Final tax may include a Monarchy surcharge."));
        if (amount > 1) {
            long rewardPerItem = OrderManager.rewardPerItem(reward, amount);
            if (rewardPerItem > 0) {
                lore.add(createRewardLore("Estimated reward per item", rewardPerItem,
                        orderTax(eco, payer, requester, rewardPerItem)));
            }
        }
    }

    private static void addBountyRewardLore(List<Component> lore, OrderRequest request, long reward, int amount,
                                            @Nullable EconomyManager eco, @Nullable UUID payer) {
        if (request == null || !QuestManager.BOT_UUID.equals(request.requester) || !request.serverCoversOrderTax) {
            addRewardLore(lore, reward, amount, eco, payer, request == null ? null : request.requester);
            return;
        }
        lore.add(MenuUiSupport.labeledValue("Reward", EconomyCraft.formatMoney(reward), MenuUiSupport.LABEL_PRIMARY_COLOR));
        lore.add(MenuUiSupport.hint("The board covers tax; you receive the full reward."));
        if (amount > 1) {
            long rewardPerItem = OrderManager.rewardPerItem(reward, amount);
            if (rewardPerItem > 0) {
                lore.add(MenuUiSupport.labeledValue("Reward per item", EconomyCraft.formatMoney(rewardPerItem),
                        MenuUiSupport.LABEL_PRIMARY_COLOR));
            }
        }
    }

    /** Marks a bot-posted order as a server bounty: funded by the weekly mint, one-shot, never reposted. */
    private static void addBountyLore(List<Component> lore, OrderRequest request) {
        if (request != null && QuestManager.BOT_UUID.equals(request.requester)) {
            lore.add(MenuUiSupport.labeledValue("Bounty", "server-funded", MenuUiSupport.LABEL_SECONDARY_COLOR));
        }
    }

    private static void addNoteLore(List<Component> lore, OrderRequest request) {
        if (request != null && request.description != null && !request.description.isBlank()) {
            net.minecraft.network.chat.MutableComponent line = Component.literal("Note: ")
                    .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GREEN));
            line.append(com.reazip.economycraft.motd.MotdFormatter.formatLine(request.description)
                    .copy().withStyle(ChatFormatting.GREEN));
            lore.add(line);
        }
    }

    private static String amountProgress(OrderRequest request) {
        return request.deliveredAmount() + "/" + Math.max(request.amount, request.originalAmount) + " Delivered";
    }

    public static void startRequest(ServerPlayer player, EconomyManager eco) {
        startRequest(player, eco, null);
    }

    public static void startRequest(ServerPlayer player, EconomyManager eco, @Nullable String initialQuery) {
        if (eco.getOrders().hasReachedLimit(player.getUUID())) {
            EconomySounds.failure(player);
            player.sendSystemMessage(Component.literal("You have reached your limit of "
                            + eco.getOrders().getEffectiveLimit(player.getUUID()) + " active order request(s).")
                    .withStyle(ChatFormatting.RED));
            open(player, eco);
            return;
        }
        ItemPickerUi.open(player, "What do you want?", ItemPickerUi.Source.INVENTORY_AND_ALL, null, initialQuery,
                (picker, choice) -> chooseAmount(picker, eco, choice.prototype()),
                p -> open(p, eco));
    }

    private static void chooseAmount(ServerPlayer player, EconomyManager eco, ItemStack prototype) {
        int max = SellService.MAIN_INVENTORY_SLOTS * prototype.getMaxStackSize();
        NumberInputUi.openCount(player, "How many?", prototype, "Amount", prototype.getMaxStackSize(), 1, max,
                (p, amount) -> choosePrice(p, eco, prototype, amount.intValue()),
                p -> startRequest(p, eco));
    }

    private static void choosePrice(ServerPlayer player, EconomyManager eco, ItemStack prototype, int amount) {
        NumberInputUi.openMoney(player, "What will you pay?",
                prototype.copyWithCount(Math.min(amount, prototype.getMaxStackSize())),
                "Total reward", 100L * amount, 1, EconomyManager.MAX,
                "Next: Note", price -> requestLore(player, eco, amount, price),
                (p, price) -> chooseNote(p, eco, prototype, amount, price),
                p -> chooseAmount(p, eco, prototype));
    }

    private static void chooseNote(ServerPlayer player, EconomyManager eco, ItemStack prototype, int amount, long price) {
        TextInputUi.open(player, "Add a note", "", Items.NAME_TAG,
                "Note: ", "Optional note (blank to skip)", true,
                (p, text) -> {
                    String desc = text.isBlank() ? null : text.trim();
                    if (desc != null && desc.length() > 100) {
                        desc = desc.substring(0, 100);
                    }
                    createRequest(p, eco, prototype, amount, price, desc);
                },
                p -> choosePrice(p, eco, prototype, amount));
    }

    private static List<Component> requestLore(ServerPlayer player, EconomyManager eco, int amount, long price) {
        long balance = eco.getBalance(player.getUUID(), true);

        List<Component> lore = new ArrayList<>();
        lore.add(MenuUiSupport.labeledValue("Amount", String.valueOf(amount), MenuUiSupport.LABEL_PRIMARY_COLOR));
        lore.add(MenuUiSupport.labeledValue("You pay", EconomyCraft.formatMoney(price), MenuUiSupport.LABEL_PRIMARY_COLOR));
        addRewardLore(lore, price, amount, eco, null, player.getUUID());
        lore.add(MenuUiSupport.hint("The full amount is reserved when you post."));
        if (balance < price) {
            lore.add(MenuUiSupport.line("Your balance (" + EconomyCraft.formatMoney(balance) + ") is lower than this.",
                    ChatFormatting.RED));
        }
        return lore;
    }

    private static void createRequest(ServerPlayer player, EconomyManager eco, ItemStack prototype, int amount, long price) {
        createRequest(player, eco, prototype, amount, price, null);
    }

    private static void createRequest(ServerPlayer player, EconomyManager eco, ItemStack prototype, int amount, long price, @Nullable String description) {
        if (!EconomyConfig.get().orders.enabled) {
            EconomySounds.failure(player);
            player.sendSystemMessage(Component.literal("Orders are disabled.").withStyle(ChatFormatting.RED));
            player.closeContainer();
            return;
        }
        if (eco.getOrders().hasReachedLimit(player.getUUID())) {
            EconomySounds.failure(player);
            player.sendSystemMessage(Component.literal("You have reached your limit of "
                            + eco.getOrders().getEffectiveLimit(player.getUUID()) + " active order request(s).")
                    .withStyle(ChatFormatting.RED));
            open(player, eco);
            return;
        }
        OrderRequest request = OrderFulfillment.createEscrowedRequest(eco, player.getUUID(), prototype.copyWithCount(1), amount, price, description);
        if (request == null) {
            EconomySounds.failure(player);
            player.sendSystemMessage(Component.literal("You can't afford to reserve " + EconomyCraft.formatMoney(price))
                    .withStyle(ChatFormatting.RED));
            open(player, eco);
            return;
        }

        long tax = orderTax(eco, null, player.getUUID(), price);
        EconomySounds.success(player);
        player.sendSystemMessage(Component.literal("Requested " + amount + "x "
                        + prototype.getHoverName().getString() + " for " + EconomyCraft.formatMoney(price)
                        + (tax > 0 ? " (estimated fulfiller payout: " + EconomyCraft.formatMoney(price - tax) + ")" : ""))
                .withStyle(ChatFormatting.GREEN));
        open(player, eco);
    }

    private static class RequestMenu extends CompatMenu implements RequestContext {
        private final OrderManager orders;
        private final EconomyManager eco;
        private final ServerPlayer viewer;
        private final boolean questBoard;
        @Nullable private final String query;
        private SortMode sort;
        private boolean mineOnly;
        private List<OrderRequest> requests;
        private final SimpleContainer container;
        private final int rows;
        private final int itemsPerPage;
        private final int navRowStart;
        private int page;
        private final Runnable listener = this::updatePage;

        RequestMenu(int id, Inventory inv, OrderManager orders, EconomyManager eco, ServerPlayer viewer, int page,
                    @Nullable String query, SortMode sort, boolean mineOnly, boolean questBoard) {
            this(id, inv, orders, eco, viewer, page, query, sort, mineOnly, questBoard,
                    resolveRequests(orders, eco, query, sort, mineOnly, viewer, questBoard));
        }

        private RequestMenu(int id, Inventory inv, OrderManager orders, EconomyManager eco, ServerPlayer viewer, int page,
                            @Nullable String query, SortMode sort, boolean mineOnly, boolean questBoard,
                            List<OrderRequest> resolved) {
            super(MenuUiSupport.getMenuType(MenuUiSupport.listMenuRows(resolved.size())), id);
            this.orders = orders;
            this.eco = eco;
            this.viewer = viewer;
            this.questBoard = questBoard;
            this.page = page;
            this.query = query;
            this.sort = sort;
            this.mineOnly = mineOnly;
            this.rows = MenuUiSupport.listMenuRows(resolved.size());
            this.itemsPerPage = (rows - 1) * 9;
            this.navRowStart = itemsPerPage;
            this.container = new SimpleContainer(rows * 9);
            this.requests = resolved;
            renderPage();
            orders.addListener(listener);
            for (Slot slot : MenuUiSupport.readOnlyGridSlots(container, rows * 9)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 18 + rows * 18 + 14)) {
                this.addSlot(slot);
            }
        }

        private static List<OrderRequest> resolveRequests(OrderManager orders, EconomyManager eco,
                                                         @Nullable String query, SortMode sort,
                                                         boolean mineOnly, ServerPlayer viewer, boolean questBoard) {
            List<OrderRequest> list = new ArrayList<>(orders.getRequests());
            var server = viewer.level().getServer();
            if (questBoard) {
                list.removeIf(r -> !eco.getQuests().isQuestOrder(r));
            } else {
                list.removeIf(r -> eco.getQuests().isQuestOrder(r)
                        || MenuUiSupport.resolvePlayerName(server, r.requester) == null);
            }
            if (query != null && !query.isBlank()) {
                list.removeIf(r -> !MenuUiSupport.matchesSearch(r.item, query));
            }
            if (mineOnly) {
                list.removeIf(r -> !viewer.getUUID().equals(r.requester));
            }
            if (sort == SortMode.PRICE_ASC) {
                list.sort(Comparator.comparingLong(r -> r.price));
            } else if (sort == SortMode.PRICE_DESC) {
                list.sort((a, b) -> Long.compare(b.price, a.price));
            }
            return list;
        }

        @Override
        public void updatePage() {
            List<OrderRequest> updated = resolveRequests(orders, eco, query, sort, mineOnly, viewer, questBoard);
            if (MenuUiSupport.listMenuRows(updated.size()) != rows) {
                OrdersUi.open(viewer, eco, 0, query, sort, mineOnly, questBoard);
                return;
            }
            requests = updated;
            renderPage();
        }

        private void cycleSort() {
            if (questBoard) {
                sort = switch (sort) {
                    case DEFAULT -> SortMode.PRICE_ASC;
                    case PRICE_ASC -> SortMode.PRICE_DESC;
                    case PRICE_DESC -> SortMode.DEFAULT;
                };
                return;
            }
            if (mineOnly) {
                mineOnly = false;
                sort = SortMode.DEFAULT;
            } else if (sort == SortMode.DEFAULT) {
                sort = SortMode.PRICE_ASC;
            } else if (sort == SortMode.PRICE_ASC) {
                sort = SortMode.PRICE_DESC;
            } else {
                sort = SortMode.DEFAULT;
                mineOnly = true;
            }
        }

        private void renderPage() {
            container.clearContent();
            int totalPages = MenuUiSupport.totalPages(requests.size(), itemsPerPage);
            page = Math.min(page, totalPages - 1);
            int start = page * itemsPerPage;

            var server = viewer.level().getServer();

            for (int i = 0; i < itemsPerPage; i++) {
                int index = start + i;
                if (index >= requests.size()) break;

                OrderRequest r = requests.get(index);
                ItemStack display = r.item.copy();

                boolean mine = viewer.getUUID().equals(r.requester);
                String reqName = questBoard ? "Quest Board" : MenuUiSupport.resolvePlayerName(server, r.requester);

                List<Component> lore = new ArrayList<>();
                addBountyRewardLore(lore, r, r.price, r.amount, eco, viewer.getUUID());
                addBountyLore(lore, r);
                addNoteLore(lore, r);
                lore.add(MenuUiSupport.labeledValue("Amount", amountProgress(r),
                        MenuUiSupport.LABEL_PRIMARY_COLOR));
                lore.add(MenuUiSupport.labeledValue("Requester", mine ? "you" : reqName, MenuUiSupport.LABEL_PRIMARY_COLOR));
                lore.add(MenuUiSupport.hint(ExpirationUtil.expiresInLabel(r.expiresAt)));
                lore.add(MenuUiSupport.labeledValue("Click", mine ? "Cancel request" : "Fulfill it",
                        MenuUiSupport.LABEL_SECONDARY_COLOR));
                if (MenuUiSupport.hasContainerContents(r.item)) {
                    lore.add(MenuUiSupport.labeledValue("Ctrl+Q", "Preview contents", MenuUiSupport.LABEL_SECONDARY_COLOR));
                }
                display.set(DataComponents.LORE, new ItemLore(lore));
                display.setCount(1);
                container.setItem(i, display);
            }

            if (requests.isEmpty()) {
                container.setItem(Math.min(4, itemsPerPage - 1), questBoard
                        ? MenuUiSupport.button(Items.BOOK, "No active bounties right now", ChatFormatting.YELLOW)
                        : MenuUiSupport.button(Items.BOOK, "No open requests", ChatFormatting.YELLOW,
                                MenuUiSupport.hint("Click \"New request\" below to post one")));
            }

            if (page > 0) container.setItem(navRowStart + 3, MenuUiSupport.prevPageButton());
            if (start + itemsPerPage < requests.size()) container.setItem(navRowStart + 5, MenuUiSupport.nextPageButton());

            container.setItem(navRowStart, MenuUiSupport.createBalanceItem(eco, viewer.getUUID(), viewer,
                    IdentityCompat.of(viewer).name()));

            container.setItem(navRowStart + 1, questBoard
                    ? MenuUiSupport.button(Items.HOPPER, "Sort", MenuUiSupport.LABEL_PRIMARY_COLOR,
                            MenuUiSupport.italicHint("Click to cycle"),
                            MenuUiSupport.toggleOption("Recently Listed", sort == SortMode.DEFAULT),
                            MenuUiSupport.toggleOption("Lowest Reward", sort == SortMode.PRICE_ASC),
                            MenuUiSupport.toggleOption("Highest Reward", sort == SortMode.PRICE_DESC))
                    : MenuUiSupport.button(Items.HOPPER, "Sort", MenuUiSupport.LABEL_PRIMARY_COLOR,
                            MenuUiSupport.italicHint("Click to cycle"),
                            MenuUiSupport.toggleOption("Recently Listed", !mineOnly && sort == SortMode.DEFAULT),
                            MenuUiSupport.toggleOption("Lowest Reward", !mineOnly && sort == SortMode.PRICE_ASC),
                            MenuUiSupport.toggleOption("Highest Reward", !mineOnly && sort == SortMode.PRICE_DESC),
                            MenuUiSupport.toggleOption("Mine Only", mineOnly)));

            container.setItem(navRowStart + 2, questBoard
                    ? MenuUiSupport.button(Items.BOOK, "Server bounties", ChatFormatting.GREEN,
                            MenuUiSupport.hint("Fulfill a bounty to earn its listed reward."))
                    : MenuUiSupport.button(Items.WRITABLE_BOOK, "New request", ChatFormatting.GREEN,
                            MenuUiSupport.hint("Pick any item and name your price.")));

            container.setItem(navRowStart + 4, MenuUiSupport.pageIndicator(page, totalPages));

            if (EconomyPermissions.checkCommand(viewer, Nodes.COMMAND_DELIVERIES)) {
                container.setItem(navRowStart + 6, MenuUiSupport.button(Items.ENDER_CHEST, "Deliveries",
                        ChatFormatting.LIGHT_PURPLE, MenuUiSupport.hint("Items waiting to be collected")));
            }

            container.setItem(navRowStart + 7, MenuUiSupport.button(Items.NETHER_STAR, "Main menu", ChatFormatting.YELLOW));

            boolean searching = query != null && !query.isBlank();
            container.setItem(navRowStart + 8, searching
                    ? MenuUiSupport.clearSearchButton(query)
                    : MenuUiSupport.searchButton());

            MenuUiSupport.fillFooter(container);
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (kind == ClickKind.THROW && slot >= 0 && slot < navRowStart) {
                int index = page * itemsPerPage + slot;
                if (index < requests.size() && MenuUiSupport.hasContainerContents(requests.get(index).item)) {
                    ContainerPreviewUi.open(viewer, requests.get(index).item,
                            () -> OrdersUi.open(viewer, eco, page, query, sort, mineOnly, questBoard));
                }
                return true;
            }
            if (kind != ClickKind.PICKUP) return false;

            if (slot >= 0 && slot < navRowStart) {
                int index = page * itemsPerPage + slot;
                if (index < requests.size()) {
                    OrderRequest req = requests.get(index);
                    if (req.requester.equals(viewer.getUUID())) {
                        EconomySounds.click(viewer);
                        openRemove(viewer, req);
                    } else {
                        // No item gate here: offering without holding the goods is allowed
                        // (offer now, gather later). Fulfillment itself still validates at
                        // confirm time, and the review screens show the offerer's current
                        // holding so the requester decides with eyes open.
                        EconomySounds.click(viewer);
                        openConfirm(viewer, req);
                    }
                    return true;
                }
            }
            if (slot == navRowStart + 3 && page > 0) { EconomySounds.page(viewer); page--; updatePage(); return true; }
            if (slot == navRowStart + 5 && (page + 1) * itemsPerPage < requests.size()) { EconomySounds.page(viewer); page++; updatePage(); return true; }
            if (slot == navRowStart + 1) {
                EconomySounds.click(viewer);
                cycleSort();
                page = 0;
                updatePage();
                return true;
            }
            if (slot == navRowStart + 2) {
                if (questBoard) return true;
                EconomySounds.click(viewer);
                viewer.closeContainer();
                startRequest(viewer, eco);
                return true;
            }
            if (slot == navRowStart + 6) {
                if (EconomyPermissions.checkCommand(viewer, Nodes.COMMAND_DELIVERIES)) {
                    EconomySounds.click(viewer);
                    viewer.closeContainer();
                    openClaims(viewer, eco);
                }
                return true;
            }
            if (slot == navRowStart + 7) {
                EconomySounds.click(viewer);
                viewer.closeContainer();
                HubUi.open(viewer);
                return true;
            }
            if (slot == navRowStart + 8) {
                EconomySounds.click(viewer);
                if (query != null && !query.isBlank()) {
                    OrdersUi.open(viewer, eco, 0, null, sort, mineOnly, questBoard);
                } else {
                    TextInputUi.openSearch(viewer, questBoard ? "Search Quest Board" : "Search Orders",
                            (p, q) -> OrdersUi.open(p, eco, 0, q, sort, mineOnly, questBoard));
                }
                return true;
            }
            return false;
        }

        @Override
        public void openConfirm(ServerPlayer player, OrderRequest req) {
            MenuUiSupport.openMenu(player, "Confirm", (id, inv) -> new ConfirmMenu(id, inv, req, RequestMenu.this));
        }

        @Override
        public void openRemove(ServerPlayer player, OrderRequest req) {
            MenuUiSupport.openMenu(player, "Remove", (id, inv) -> new RemoveMenu(id, inv, req, RequestMenu.this));
        }

        @Override
        public EconomyManager eco() {
            return eco;
        }

        @Override
        public OrderManager orders() {
            return orders;
        }

        @Override
        public ServerPlayer viewer() {
            return viewer;
        }

        @Override
        public @Nullable String query() {
            return query;
        }

        @Override
        public SortMode sort() {
            return sort;
        }

        @Override
        public boolean mineOnly() {
            return mineOnly;
        }

        @Override
        public boolean questBoard() {
            return questBoard;
        }

        @Override
        public void backToList(ServerPlayer player) {
            OrdersUi.open(player, eco, 0, query, sort, mineOnly, questBoard);
        }

        @Override
        public void removed(Player player) {
            super.removed(player);
            orders.removeListener(listener);
        }
    }

    private static class ConfirmMenu extends CompatMenu {
        private final OrderRequest request;
        private final RequestContext parent;
        private final SimpleContainer container = new SimpleContainer(9);

        ConfirmMenu(int id, Inventory inv, OrderRequest req, RequestContext parent) {
            super(MenuType.GENERIC_9x1, id);
            this.request = req;
            this.parent = parent;

            container.setItem(MenuUiSupport.ROW_CONFIRM, MenuUiSupport.confirmButton("Choose amount",
                    MenuUiSupport.hint("Select the items and quantity to deliver."),
                    MenuUiSupport.hint("Your reward is shown before you confirm.")));

            ItemStack item = req.item.copy();
            var server = parent.viewer().level().getServer();
            String requesterName = MenuUiSupport.resolvePlayerName(server, req.requester);
            item.setCount(1);
            List<Component> itemLore = new ArrayList<>();
            addBountyRewardLore(itemLore, req, req.price, req.amount, parent.eco(), parent.viewer().getUUID());
            addBountyLore(itemLore, req);
            addNoteLore(itemLore, req);
            itemLore.add(MenuUiSupport.labeledValue("Amount", amountProgress(req), MenuUiSupport.LABEL_PRIMARY_COLOR));
            itemLore.add(MenuUiSupport.labeledValue("Requester", requesterName, MenuUiSupport.LABEL_PRIMARY_COLOR));
            int heldByViewer = OrderFulfillment.countHeld(parent.viewer(), req.item);
            itemLore.add(MenuUiSupport.labeledValue("You hold",
                    heldByViewer + " of " + req.amount, MenuUiSupport.LABEL_PRIMARY_COLOR));
            itemLore.add(MenuUiSupport.hint(ExpirationUtil.expiresInLabel(req.expiresAt)));
            if (MenuUiSupport.hasContainerContents(req.item)) {
                itemLore.add(MenuUiSupport.labeledValue("Ctrl+Q", "Preview contents", MenuUiSupport.LABEL_SECONDARY_COLOR));
            }
            item.set(DataComponents.LORE, new ItemLore(itemLore));
            container.setItem(MenuUiSupport.ROW_SUBJECT, item);

            container.setItem(MenuUiSupport.ROW_CANCEL, MenuUiSupport.cancelButton());
            if (NegotiationEvents.canNegotiateOrder(request)) {
                container.setItem(OFFER_SLOT, MenuUiSupport.button(Items.PAPER, "Offer a price",
                        ChatFormatting.GOLD,
                        MenuUiSupport.hint("Suggest a different reward"),
                        MenuUiSupport.hint("Non-binding: the requester may reprice,"),
                        MenuUiSupport.hint("and anyone can still fulfill first")));
            }
            MenuUiSupport.fillFooter(container);

            for (Slot slot : MenuUiSupport.confirmRowSlots(container)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 40)) {
                this.addSlot(slot);
            }
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (kind == ClickKind.THROW && slot == MenuUiSupport.ROW_SUBJECT && MenuUiSupport.hasContainerContents(request.item)) {
                ContainerPreviewUi.open((ServerPlayer) player, request.item,
                        () -> parent.openConfirm((ServerPlayer) player, request));
                return true;
            }
            if (kind != ClickKind.PICKUP) return false;

            if (slot == MenuUiSupport.ROW_CONFIRM) {
                ServerPlayer serverPlayer = (ServerPlayer) player;
                if (!EconomyConfig.get().orders.enabled) {
                    EconomySounds.failure(serverPlayer);
                    serverPlayer.sendSystemMessage(Component.literal("Orders are disabled.").withStyle(ChatFormatting.RED));
                    return true;
                }
                OrderRequest current = parent.orders().getRequest(request.id);
                if (current == null) {
                    fail(serverPlayer, "Request no longer available");
                    serverPlayer.closeContainer();
                    parent.backToList(serverPlayer);
                    return true;
                }
                MenuUiSupport.openMenu(serverPlayer, "Deliver",
                        (id, inv) -> new DeliveryMenu(id, inv, current, parent));
                return true;
            }

            if (slot == MenuUiSupport.ROW_CANCEL) {
                EconomySounds.click((ServerPlayer) player);
                ((ServerPlayer) player).closeContainer();
                parent.backToList((ServerPlayer) player);
                return true;
            }

            if (slot == OFFER_SLOT && NegotiationEvents.canNegotiateOrder(request)) {
                ServerPlayer serverPlayer = (ServerPlayer) player;
                OrderRequest current = parent.orders().getRequest(request.id);
                if (current == null || !NegotiationEvents.canNegotiateOrder(current)) {
                    fail(serverPlayer, "Request no longer available");
                    ((ServerPlayer) player).closeContainer();
                    parent.backToList(serverPlayer);
                    return true;
                }
                if (current.requester.equals(serverPlayer.getUUID())) {
                    fail(serverPlayer, "You cannot offer on your own request");
                    ((ServerPlayer) player).closeContainer();
                    parent.backToList(serverPlayer);
                    return true;
                }
                EconomySounds.click(serverPlayer);
                ItemStack subject = current.item.copy();
                subject.setCount(1);
                NumberInputUi.openMoney(serverPlayer, "Offer a price", subject, "Offer", current.price,
                        1, EconomyManager.MAX, "Send offer",
                        offerPrice -> List.of(
                                MenuUiSupport.labeledValue("Requested",
                                        EconomyCraft.formatMoney(current.price),
                                        MenuUiSupport.LABEL_PRIMARY_COLOR),
                                MenuUiSupport.hint("The requester is notified, not committed.")),
                        (p, offerPrice) -> submitOffer(parent, p, current.id, offerPrice),
                        p -> parent.openConfirm(p, current));
                return true;
            }
            return false;
        }

        private static void fail(ServerPlayer player, String message) {
            EconomySounds.failure(player);
            player.sendSystemMessage(Component.literal(message).withStyle(ChatFormatting.RED));
        }

        private static void submitOffer(RequestContext parent, ServerPlayer player, int requestId, long offerPrice) {
            OrderRequest current = parent.orders().getRequest(requestId);
            if (current == null || !NegotiationEvents.canNegotiateOrder(current)) {
                fail(player, "Request no longer available");
                ((ServerPlayer) player).closeContainer();
                parent.backToList(player);
                return;
            }
            if (current.requester.equals(player.getUUID())) {
                fail(player, "You cannot offer on your own request");
                ((ServerPlayer) player).closeContainer();
                parent.backToList(player);
                return;
            }
            parent.eco().getNegotiations().makeOffer(NegotiationStore.Kind.ORDER, requestId,
                    player.getUUID(), offerPrice);
            NegotiationEvents.notifyNewOffer(parent.eco(), current.requester, player.getUUID(),
                    EconomyCraft.describeItem(current.amount, current.item.getHoverName().getString()),
                    offerPrice, requestId, false);
            EconomySounds.success(player);
            player.sendSystemMessage(Component.literal("Offered " + EconomyCraft.formatMoney(offerPrice)
                            + " for " + current.item.getHoverName().getString()
                            + " — the requester was notified.")
                    .withStyle(ChatFormatting.GREEN));
            ((ServerPlayer) player).closeContainer();
            parent.backToList(player);
        }
    }

    private static class DeliveryMenu extends CompatMenu {
        private static final int DEPOSIT_ROWS = 5;
        private static final int DEPOSIT_SLOTS = DEPOSIT_ROWS * 9;
        private static final int NAV_ROW_START = DEPOSIT_SLOTS;
        private static final int NAV_ROW_END = NAV_ROW_START + 9;
        private static final int NAV_CANCEL = 1;
        private static final int NAV_CLEAR = 2;
        private static final int NAV_REQUEST = 4;
        private static final int NAV_CONFIRM = 8;

        private final OrderRequest request;
        private final RequestContext parent;
        private final ServerPlayer viewer;
        private final SimpleContainer depositContainer = new SimpleContainer(DEPOSIT_SLOTS);
        private final SimpleContainer navContainer = new SimpleContainer(9);

        DeliveryMenu(int id, Inventory inv, OrderRequest request, RequestContext parent) {
            super(MenuType.GENERIC_9x6, id);
            this.request = request;
            this.parent = parent;
            this.viewer = parent.viewer();

            for (Slot slot : MenuUiSupport.openGridSlots(depositContainer, DEPOSIT_SLOTS, this::matchesRequest)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.lockedRowSlots(navContainer, 18 + DEPOSIT_ROWS * 18)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 18 + 6 * 18 + 14)) {
                this.addSlot(slot);
            }
            renderNavRow();
        }

        private OrderRequest currentRequest() {
            return parent.orders().getRequest(request.id);
        }

        private boolean matchesRequest(ItemStack stack) {
            return !stack.isEmpty() && ItemStack.isSameItemSameComponents(stack, request.item);
        }

        private int selectedCount() {
            int count = 0;
            for (int i = 0; i < DEPOSIT_SLOTS; i++) {
                ItemStack stack = depositContainer.getItem(i);
                if (stack.isEmpty()) continue;
                try {
                    count = Math.addExact(count, stack.getCount());
                } catch (ArithmeticException overflow) {
                    return Integer.MAX_VALUE;
                }
            }
            return count;
        }

        private List<ItemStack> selectedStacks() {
            List<ItemStack> stacks = new ArrayList<>();
            for (int i = 0; i < DEPOSIT_SLOTS; i++) {
                ItemStack stack = depositContainer.getItem(i);
                if (!stack.isEmpty()) stacks.add(stack);
            }
            return stacks;
        }

        private void renderNavRow() {
            navContainer.clearContent();
            navContainer.setItem(0, MenuUiSupport.createBalanceItem(viewer));
            navContainer.setItem(NAV_CANCEL, MenuUiSupport.button(Items.BARRIER, "Back",
                    ChatFormatting.RED, MenuUiSupport.hint("Return to the request details")));
            navContainer.setItem(NAV_CLEAR, MenuUiSupport.button(Items.BUCKET, "Clear selection",
                    ChatFormatting.YELLOW, MenuUiSupport.hint("Return the deposited items to your inventory")));

            OrderRequest current = currentRequest();
            OrderRequest displayRequest = current == null ? request : current;
            ItemStack requestedItem = displayRequest.item.copy();
            requestedItem.setCount(1);
            int selected = selectedCount();
            List<Component> itemLore = new ArrayList<>();
            addBountyRewardLore(itemLore, displayRequest, displayRequest.price, displayRequest.amount,
                    parent.eco(), parent.viewer().getUUID());
            addBountyLore(itemLore, displayRequest);
            addNoteLore(itemLore, displayRequest);
            itemLore.add(MenuUiSupport.labeledValue("Remaining", String.valueOf(displayRequest.amount),
                    MenuUiSupport.LABEL_PRIMARY_COLOR));
            itemLore.add(MenuUiSupport.labeledValue("Selected", String.valueOf(selected),
                    MenuUiSupport.LABEL_PRIMARY_COLOR));
            if (current == null) itemLore.add(MenuUiSupport.line("Request no longer available", ChatFormatting.RED));
            requestedItem.set(DataComponents.LORE, new ItemLore(itemLore));
            navContainer.setItem(NAV_REQUEST, requestedItem);

            if (current == null) {
                navContainer.setItem(NAV_CONFIRM, MenuUiSupport.button(Items.BARRIER, "Request unavailable",
                        ChatFormatting.RED));
            } else {
                long payout = selected > 0 && selected <= current.amount
                        ? OrderFulfillment.payoutFor(parent.eco(), parent.viewer().getUUID(), current, selected)
                        : 0;
                navContainer.setItem(NAV_CONFIRM, MenuUiSupport.confirmButton("Deliver selected items",
                        MenuUiSupport.labeledValue("Quantity", selected + " of " + current.amount,
                                MenuUiSupport.LABEL_PRIMARY_COLOR),
                        MenuUiSupport.labeledValue("Estimated reward", EconomyCraft.formatMoney(payout),
                                MenuUiSupport.LABEL_PRIMARY_COLOR)));
            }
            MenuUiSupport.fillFooter(navContainer);
        }

        private void deliver(ServerPlayer player) {
            renderNavRow();
            if (!EconomyConfig.get().orders.enabled) {
                ConfirmMenu.fail(player, "Orders are disabled.");
                return;
            }
            OrderRequest current = currentRequest();
            if (current == null || current.item == null || current.item.isEmpty()) {
                ConfirmMenu.fail(player, "Request no longer available");
                player.closeContainer();
                parent.backToList(player);
                return;
            }
            if (current.requester.equals(player.getUUID())) {
                ConfirmMenu.fail(player, "You cannot fulfill your own request");
                return;
            }

            int selected = selectedCount();
            if (selected <= 0) {
                ConfirmMenu.fail(player, "Place the items you want to deliver in the slots above.");
                return;
            }
            if (selected > current.amount) {
                ConfirmMenu.fail(player, "This request only needs " + current.amount + " more.");
                renderNavRow();
                return;
            }

            OrderFulfillment.Result result = OrderFulfillment.fulfillExact(parent.eco(), player, current.id,
                    selected, selectedStacks());
            if (result.success()) {
                EconomySounds.success(player);
                String requesterName = QuestManager.BOT_UUID.equals(result.requester())
                        ? "Quest Board"
                        : MenuUiSupport.resolvePlayerName(player.level().getServer(), result.requester());
                if (requesterName == null) requesterName = "the requester";
                String extra = result.remaining() > 0 ? " (" + result.remaining() + " still wanted)" : "";
                player.sendSystemMessage(Component.literal("Delivered " + result.given() + "x "
                                + result.item().getHoverName().getString() + " to " + requesterName + " and earned "
                                + EconomyCraft.formatMoney(result.payout()) + extra)
                        .withStyle(ChatFormatting.GREEN));
                if (result.taken() > 0) {
                    player.sendSystemMessage(Component.literal(result.taken() + "x "
                                    + result.item().getHoverName().getString()
                                    + " is waiting in your deliveries mailbox (/eco deliveries).")
                            .withStyle(ChatFormatting.YELLOW));
                }
                parent.updatePage();
                player.closeContainer();
                parent.backToList(player);
                return;
            }

            switch (result.status()) {
                case REQUESTER_CANT_PAY -> ConfirmMenu.fail(player, "Requester can't pay");
                case FULFILLER_CANT_RECEIVE -> ConfirmMenu.fail(player, "Your balance is too high to receive this payout");
                case OWN_ORDER -> ConfirmMenu.fail(player, "You cannot fulfill your own request");
                case FULL_AMOUNT_REQUIRED -> ConfirmMenu.fail(player, "This request must be fulfilled all at once.");
                case INVALID_AMOUNT -> ConfirmMenu.fail(player, "The request changed; adjust your selected quantity.");
                case NOT_ENOUGH_ITEMS -> ConfirmMenu.fail(player, "The selected items no longer match this request.");
                default -> ConfirmMenu.fail(player, "Request no longer available");
            }
            if (result.taken() > 0) {
                player.sendSystemMessage(Component.literal(result.taken() + "x "
                                + result.item().getHoverName().getString()
                                + " is waiting in your deliveries mailbox (/eco deliveries).")
                        .withStyle(ChatFormatting.YELLOW));
            }
            depositContainer.setChanged();
            renderNavRow();
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (slot >= DEPOSIT_SLOTS && slot < NAV_ROW_END) {
                if (kind == ClickKind.PICKUP || kind == ClickKind.QUICK_MOVE) {
                    ServerPlayer serverPlayer = (ServerPlayer) player;
                    int navSlot = slot - DEPOSIT_SLOTS;
                    if (navSlot == NAV_CONFIRM) {
                        deliver(serverPlayer);
                    } else if (navSlot == NAV_CANCEL) {
                        EconomySounds.click(serverPlayer);
                        parent.openConfirm(serverPlayer, request);
                    } else if (navSlot == NAV_CLEAR) {
                        clearContainer(player, depositContainer);
                        EconomySounds.itemsStored(serverPlayer);
                        renderNavRow();
                    }
                }
                return true;
            }
            if (slot >= 0 && slot < DEPOSIT_SLOTS) {
                ItemStack carried = getCarried();
                if (!carried.isEmpty() && !matchesRequest(carried)) {
                    ConfirmMenu.fail((ServerPlayer) player, carried.getHoverName().getString()
                            + " is not the requested item.");
                    return true;
                }
            }
            return false;
        }

        @Override
        protected void afterClick(int slot, int dragType, ClickKind kind, Player player) {
            renderNavRow();
        }

        @Override
        public void removed(Player player) {
            super.removed(player);
            clearContainer(player, depositContainer);
        }

        @Override
        public ItemStack quickMoveStack(Player player, int index) {
            Slot slot = getSlot(index);
            if (slot == null || !slot.hasItem()) return ItemStack.EMPTY;
            ItemStack original = slot.getItem();
            ItemStack copy = original.copy();

            boolean moved;
            if (index < DEPOSIT_SLOTS) {
                moved = moveItemStackTo(original, NAV_ROW_END, slots.size(), true);
            } else if (index >= NAV_ROW_END) {
                if (!matchesRequest(original)) {
                    ConfirmMenu.fail((ServerPlayer) player, original.getHoverName().getString()
                            + " is not the requested item.");
                    return ItemStack.EMPTY;
                }
                moved = moveItemStackTo(original, 0, DEPOSIT_SLOTS, false);
            } else {
                return ItemStack.EMPTY;
            }

            if (!moved) return ItemStack.EMPTY;
            if (original.isEmpty()) slot.set(ItemStack.EMPTY);
            else slot.setChanged();
            renderNavRow();
            return copy;
        }
    }

    private static class RemoveMenu extends CompatMenu {
        private final OrderRequest request;
        private final RequestContext parent;
        private final SimpleContainer container = new SimpleContainer(9);

        RemoveMenu(int id, Inventory inv, OrderRequest req, RequestContext parent) {
            super(MenuType.GENERIC_9x1, id);
            this.request = req;
            this.parent = parent;

            container.setItem(MenuUiSupport.ROW_CONFIRM, MenuUiSupport.confirmButton("Confirm"));

            ItemStack item = req.item.copy();
            List<Component> itemLore = new ArrayList<>();
            addRewardLore(itemLore, req.price, req.amount, parent.eco(), null, req.requester);
            addNoteLore(itemLore, req);
            itemLore.add(MenuUiSupport.labeledValue("Amount", amountProgress(req), MenuUiSupport.LABEL_PRIMARY_COLOR));
            itemLore.add(MenuUiSupport.hint(ExpirationUtil.expiresInLabel(req.expiresAt)));
            itemLore.add(MenuUiSupport.line("This will remove the request", ChatFormatting.RED));
            item.set(DataComponents.LORE, new ItemLore(itemLore));
            container.setItem(MenuUiSupport.ROW_SUBJECT, item);

            container.setItem(MenuUiSupport.ROW_CANCEL, MenuUiSupport.cancelButton());
            if (NegotiationEvents.canNegotiateOrder(request)) {
                container.setItem(EDIT_PRICE_SLOT, MenuUiSupport.button(Items.NAME_TAG, "Edit reward",
                        ChatFormatting.AQUA, MenuUiSupport.hint("Reprice without reposting")));
                container.setItem(EDIT_DESC_SLOT, MenuUiSupport.button(Items.WRITABLE_BOOK, "Edit note",
                        ChatFormatting.AQUA, MenuUiSupport.hint("Update or clear note")));
                int offerCount = parent.eco().getNegotiations()
                        .countFor(NegotiationStore.Kind.ORDER, request.id);
                if (offerCount > 0) {
                    container.setItem(OFFERS_SLOT, MenuUiSupport.button(Items.BOOK,
                            "Offers (" + offerCount + ")", ChatFormatting.GOLD,
                            MenuUiSupport.hint("Review fulfiller offers")));
                }
            }
            MenuUiSupport.fillFooter(container);

            for (Slot slot : MenuUiSupport.confirmRowSlots(container)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 40)) {
                this.addSlot(slot);
            }
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (kind != ClickKind.PICKUP) return false;

            if (slot == MenuUiSupport.ROW_CONFIRM) {
                ServerPlayer serverPlayer = (ServerPlayer) player;
                OrderFulfillment.CancelStatus status = OrderFulfillment.cancel(parent.eco(), serverPlayer.getUUID(), request.id);
                switch (status) {
                    case OK -> {
                        EconomySounds.itemPickedUp(serverPlayer);
                        serverPlayer.sendSystemMessage(Component.literal("Request removed").withStyle(ChatFormatting.GREEN));
                    }
                    case REFUND_FAILED -> {
                        EconomySounds.failure(serverPlayer);
                        serverPlayer.sendSystemMessage(Component.literal("Your balance is too high to receive the refund").withStyle(ChatFormatting.RED));
                    }
                    default -> {
                        EconomySounds.failure(serverPlayer);
                        serverPlayer.sendSystemMessage(Component.literal("Request no longer available").withStyle(ChatFormatting.RED));
                    }
                }
                ((ServerPlayer) player).closeContainer();
                parent.backToList(serverPlayer);
                return true;
            }
            if (slot == MenuUiSupport.ROW_CANCEL) {
                EconomySounds.click((ServerPlayer) player);
                ((ServerPlayer) player).closeContainer();
                parent.backToList((ServerPlayer) player);
                return true;
            }
            if (slot == EDIT_PRICE_SLOT && NegotiationEvents.canNegotiateOrder(request)) {
                ServerPlayer serverPlayer = (ServerPlayer) player;
                OrderRequest current = parent.orders().getRequest(request.id);
                if (current == null || !current.requester.equals(serverPlayer.getUUID())) {
                    failStatic(serverPlayer, "Request no longer available");
                    ((ServerPlayer) player).closeContainer();
                    parent.backToList(serverPlayer);
                    return true;
                }
                EconomySounds.click(serverPlayer);
                ItemStack subject = current.item.copy();
                subject.setCount(1);
                NumberInputUi.openMoney(serverPlayer, "Edit reward", subject, "Total reward", current.price,
                        1, EconomyManager.MAX, "Confirm and update",
                        newPrice -> requestLore(serverPlayer, parent.eco(), current.amount, newPrice),
                        (p, newPrice) -> applyRewardEdit(parent, p, current.id, newPrice),
                        p -> parent.openRemove(p, current));
                return true;
            }
            if (slot == EDIT_DESC_SLOT && NegotiationEvents.canNegotiateOrder(request)) {
                ServerPlayer serverPlayer = (ServerPlayer) player;
                OrderRequest current = parent.orders().getRequest(request.id);
                if (current == null || !current.requester.equals(serverPlayer.getUUID())) {
                    failStatic(serverPlayer, "Request no longer available");
                    ((ServerPlayer) player).closeContainer();
                    parent.backToList(serverPlayer);
                    return true;
                }
                EconomySounds.click(serverPlayer);
                TextInputUi.open(serverPlayer, "Edit note", current.description == null ? "" : current.description,
                        Items.NAME_TAG, "Note: ", "Optional note (blank to clear)", true,
                        (p, newDesc) -> applyDescriptionEdit(parent, p, current.id, newDesc),
                        p -> parent.openRemove(p, current));
                return true;
            }
            if (slot == OFFERS_SLOT && NegotiationEvents.canNegotiateOrder(request)) {
                EconomySounds.click((ServerPlayer) player);
                openOffers(parent, (ServerPlayer) player, request.id);
                return true;
            }
            return false;
        }

        private static void fail(ServerPlayer player, String message) {
            EconomySounds.failure(player);
            player.sendSystemMessage(Component.literal(message).withStyle(ChatFormatting.RED));
        }
    }

    private static void applyDescriptionEdit(RequestContext parent, ServerPlayer player, int requestId, String newDesc) {
        String desc = (newDesc == null || newDesc.isBlank()) ? null : newDesc.trim();
        if (desc != null && desc.length() > 100) {
            desc = desc.substring(0, 100);
        }
        OrderFulfillment.SetDescriptionStatus status =
                OrderFulfillment.setDescription(parent.eco(), player.getUUID(), requestId, desc);
        switch (status) {
            case OK -> {
                EconomySounds.success(player);
                if (desc == null) {
                    player.sendSystemMessage(Component.literal("Cleared request note.")
                            .withStyle(ChatFormatting.GREEN));
                } else {
                    Component msg = Component.literal("Updated request note: ")
                            .withStyle(ChatFormatting.GREEN)
                            .append(com.reazip.economycraft.motd.MotdFormatter.formatLine(desc));
                    player.sendSystemMessage(msg);
                }
            }
            default -> failStatic(player, "Request no longer available");
        }
        ((ServerPlayer) player).closeContainer();
        parent.backToList(player);
    }

    private static void applyRewardEdit(RequestContext parent, ServerPlayer player, int requestId, long newPrice) {
        OrderFulfillment.RepriceStatus status =
                OrderFulfillment.setPrice(parent.eco(), player.getUUID(), requestId, newPrice);
        switch (status) {
            case OK -> {
                OrderRequest current = parent.orders().getRequest(requestId);
                String desc = current == null ? "request #" + requestId
                        : EconomyCraft.describeItem(current.amount,
                                current.item.getHoverName().getString());
                for (NegotiationStore.Offer offer : parent.eco().getNegotiations()
                        .offersFor(NegotiationStore.Kind.ORDER, requestId)) {
                    NegotiationEvents.notifyRepriced(parent.eco(), offer.proposer(), desc, newPrice);
                }
                EconomySounds.success(player);
                player.sendSystemMessage(Component.literal("Reward updated to "
                                + EconomyCraft.formatMoney(newPrice))
                        .withStyle(ChatFormatting.GREEN));
            }
            case CANT_AFFORD_RAISE ->
                    failStatic(player, "You can't afford to reserve " + EconomyCraft.formatMoney(newPrice));
            case REFUND_FAILED ->
                    failStatic(player, "Your balance is too high to receive the refund");
            default -> failStatic(player, "Request no longer available");
        }
        ((ServerPlayer) player).closeContainer();
        parent.backToList(player);
    }

    private static void failStatic(ServerPlayer player, String message) {
        EconomySounds.failure(player);
        player.sendSystemMessage(Component.literal(message).withStyle(ChatFormatting.RED));
    }

    /**
     * What the request screens need from whatever opened them. The list screen implements it with
     * its live page state; the offers hub supplies {@link BareContext}, which has no list behind
     * it — so Back leaves to the orders list instead of to a page that was never open.
     */
    private interface RequestContext {
        EconomyManager eco();

        OrderManager orders();

        ServerPlayer viewer();

        @Nullable String query();

        SortMode sort();

        boolean mineOnly();

        boolean questBoard();

        void openConfirm(ServerPlayer player, OrderRequest req);

        void openRemove(ServerPlayer player, OrderRequest req);

        /** Back to the request list, preserving whatever list state the context carries. */
        void backToList(ServerPlayer player);

        /** Refresh the screen behind this one; a bare context has none, so it leaves instead. */
        void updatePage();
    }

    /** The offers hub's context: nothing behind it but the orders list itself. */
    private record BareContext(EconomyManager eco, OrderManager orders, ServerPlayer viewer)
            implements RequestContext {
        @Override
        public @Nullable String query() {
            return null;
        }

        @Override
        public SortMode sort() {
            return SortMode.DEFAULT;
        }

        @Override
        public boolean mineOnly() {
            return false;
        }

        @Override
        public boolean questBoard() {
            return false;
        }

        @Override
        public void openConfirm(ServerPlayer player, OrderRequest req) {
            MenuUiSupport.openMenu(player, "Confirm", (id, inv) -> new ConfirmMenu(id, inv, req, this));
        }

        @Override
        public void openRemove(ServerPlayer player, OrderRequest req) {
            MenuUiSupport.openMenu(player, "Remove", (id, inv) -> new RemoveMenu(id, inv, req, this));
        }

        @Override
        public void backToList(ServerPlayer player) {
            OrdersUi.open(player, eco, 0, null, SortMode.DEFAULT, false);
        }

        @Override
        public void updatePage() {
            backToList(viewer);
        }
    }

    /**
     * Entry point for the offers hub: the review screen for one request, with no list context
     * behind it. Deliberately no permission check — the caller (the hub) already gated on its own
     * node, and this only ever shows offers on the viewer's own request.
     */
    public static void openOffersFor(ServerPlayer player, int requestId) {
        EconomyManager eco = EconomyCraft.getManager(player.level().getServer());
        openOffers(new BareContext(eco, eco.getOrders(), player), player, requestId);
    }

    private static void openOffers(RequestContext parent, ServerPlayer player, int requestId) {
        MenuUiSupport.openMenu(player, "Offers", (id, inv) ->
                new OrderOffersMenu(id, inv, parent, requestId));
    }

    /**
     * What the review screens show for an offerer's backing: their current holding of the
     * requested item, or unknown when they are offline (inventories can't be read then).
     * Returns -1 when unknown.
     */
    private static int holdingOf(RequestContext parent, OrderRequest req, UUID proposer) {
        if (req == null || req.item == null || req.item.isEmpty()) return -1;
        ServerPlayer online = parent.eco().getServer().getPlayerList().getPlayer(proposer);
        if (online == null) return -1;
        return OrderFulfillment.countHeld(online, req.item);
    }

    private static void addHoldingLore(List<Component> lore, int holds) {
        if (holds < 0) {
            lore.add(MenuUiSupport.labeledValue("Holds", "unknown (offline)",
                    MenuUiSupport.LABEL_SECONDARY_COLOR));
        } else {
            lore.add(MenuUiSupport.labeledValue("Holds", String.valueOf(holds),
                    MenuUiSupport.LABEL_PRIMARY_COLOR));
            if (holds == 0) {
                lore.add(MenuUiSupport.line("They hold none of this yet.", ChatFormatting.RED));
            }
        }
    }

    private static class OrderOffersMenu extends CompatMenu {
        private final RequestContext parent;
        private final int requestId;
        private final List<NegotiationStore.Offer> offers;
        private final SimpleContainer container;
        private final int navRowStart;

        OrderOffersMenu(int id, Inventory inv, RequestContext parent, int requestId) {
            super(MenuUiSupport.getMenuType(MenuUiSupport.listMenuRows(Math.max(1,
                    parent.eco().getNegotiations().countFor(NegotiationStore.Kind.ORDER, requestId)))), id);
            this.parent = parent;
            this.requestId = requestId;
            List<NegotiationStore.Offer> visible = new ArrayList<>();
            for (NegotiationStore.Offer offer : parent.eco().getNegotiations()
                    .offersFor(NegotiationStore.Kind.ORDER, requestId)) {
                if (MenuUiSupport.resolvePlayerName(parent.eco().getServer(), offer.proposer()) != null) {
                    visible.add(offer);
                }
            }
            this.offers = visible;
            int rows = MenuUiSupport.listMenuRows(Math.max(1, offers.size()));
            this.navRowStart = (rows - 1) * 9;
            this.container = new SimpleContainer(rows * 9);
            renderPage(rows);
            for (Slot slot : MenuUiSupport.readOnlyGridSlots(container, rows * 9)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 18 + rows * 18 + 14)) {
                this.addSlot(slot);
            }
        }

        private void renderPage(int rows) {
            container.clearContent();
            OrderRequest req = parent.orders().getRequest(requestId);
            for (int i = 0; i < navRowStart && i < offers.size(); i++) {
                NegotiationStore.Offer offer = offers.get(i);
                String name = MenuUiSupport.resolvePlayerName(parent.eco().getServer(), offer.proposer());
                ItemStack row = new ItemStack(Items.PAPER);
                List<Component> lore = new ArrayList<>();
                lore.add(MenuUiSupport.labeledValue("Offer",
                        EconomyCraft.formatMoney(offer.price()), MenuUiSupport.LABEL_PRIMARY_COLOR));
                if (req != null) {
                    lore.add(MenuUiSupport.labeledValue("Requested",
                            EconomyCraft.formatMoney(req.price), MenuUiSupport.LABEL_PRIMARY_COLOR));
                }
                addHoldingLore(lore, holdingOf(parent, req, offer.proposer()));
                lore.add(MenuUiSupport.labeledValue("Click", "Accept or decline",
                        MenuUiSupport.LABEL_SECONDARY_COLOR));
                row.set(DataComponents.CUSTOM_NAME, Component.literal(name == null ? "?" : name)
                        .withStyle(s -> s.withItalic(false).withBold(true).withColor(ChatFormatting.YELLOW)));
                row.set(DataComponents.LORE, new ItemLore(lore));
                container.setItem(i, row);
            }
            if (offers.isEmpty()) {
                container.setItem(4, MenuUiSupport.button(Items.BOOK, "No offers",
                        ChatFormatting.YELLOW, MenuUiSupport.hint("New offers appear here")));
            }
            container.setItem(navRowStart + 4, MenuUiSupport.button(Items.BARRIER, "Back",
                    ChatFormatting.RED));
            MenuUiSupport.fillFooter(container);
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (kind != ClickKind.PICKUP) return false;
            if (slot >= 0 && slot < navRowStart && slot < offers.size()) {
                EconomySounds.click(parent.viewer());
                NegotiationStore.Offer offer = offers.get(slot);
                MenuUiSupport.openMenu(parent.viewer(), "Offer", (id, inv) ->
                        new OrderOfferDecisionMenu(id, inv, parent, requestId, offer));
                return true;
            }
            if (slot == navRowStart + 4) {
                EconomySounds.click(parent.viewer());
                OrderRequest req = parent.orders().getRequest(requestId);
                parent.viewer().closeContainer();
                if (req != null && req.requester.equals(parent.viewer().getUUID())) {
                    parent.openRemove(parent.viewer(), req);
                } else {
                    parent.backToList(parent.viewer());
                }
                return true;
            }
            return false;
        }
    }

    private static class OrderOfferDecisionMenu extends CompatMenu {
        private static final int BACK_SLOT = 0;
        private final RequestContext parent;
        private final int requestId;
        private final NegotiationStore.Offer offer;
        private final SimpleContainer container = new SimpleContainer(9);

        OrderOfferDecisionMenu(int id, Inventory inv, RequestContext parent, int requestId,
                               NegotiationStore.Offer offer) {
            super(MenuType.GENERIC_9x1, id);
            this.parent = parent;
            this.requestId = requestId;
            this.offer = offer;

            container.setItem(BACK_SLOT, MenuUiSupport.backButton());
            container.setItem(MenuUiSupport.ROW_CANCEL, MenuUiSupport.button(
                    ItemsCompat.redStainedGlassPane(), "Decline", ChatFormatting.DARK_RED));

            String name = MenuUiSupport.resolvePlayerName(parent.eco().getServer(), offer.proposer());
            ItemStack subject = new ItemStack(Items.PAPER);
            subject.set(DataComponents.CUSTOM_NAME, Component.literal(
                            EconomyCraft.formatMoney(offer.price()) + " from " + (name == null ? "?" : name))
                    .withStyle(s -> s.withItalic(false).withBold(true).withColor(ChatFormatting.YELLOW)));
            List<Component> subjectLore = new ArrayList<>();
            subjectLore.add(MenuUiSupport.hint("Accepting reprices the request;"));
            subjectLore.add(MenuUiSupport.hint("a higher reward holds more escrow."));
            addHoldingLore(subjectLore, holdingOf(parent, parent.orders().getRequest(requestId), offer.proposer()));
            subject.set(DataComponents.LORE, new ItemLore(subjectLore));
            container.setItem(MenuUiSupport.ROW_SUBJECT, subject);
            container.setItem(MenuUiSupport.ROW_CONFIRM, MenuUiSupport.confirmButton("Accept"));
            MenuUiSupport.fillFooter(container);

            for (Slot slot : MenuUiSupport.confirmRowSlots(container)) {
                this.addSlot(slot);
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 40)) {
                this.addSlot(slot);
            }
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (kind != ClickKind.PICKUP) return false;
            if (slot == MenuUiSupport.ROW_CONFIRM) {
                accept();
                return true;
            }
            if (slot == MenuUiSupport.ROW_CANCEL) {
                decline();
                return true;
            }
            if (slot == BACK_SLOT) {
                EconomySounds.click(parent.viewer());
                openOffers(parent, parent.viewer(), requestId);
                return true;
            }
            return false;
        }

        private String describe(OrderRequest req) {
            return EconomyCraft.describeItem(req.amount, req.item.getHoverName().getString());
        }

        private void accept() {
            OrderRequest req = parent.orders().getRequest(requestId);
            if (req == null || !req.requester.equals(parent.viewer().getUUID())
                    || !NegotiationEvents.canNegotiateOrder(req)) {
                fail("Request no longer available");
                return;
            }
            NegotiationStore.Offer current = parent.eco().getNegotiations()
                    .offerFrom(NegotiationStore.Kind.ORDER, requestId, offer.proposer());
            if (current == null) {
                fail("Offer no longer available");
                return;
            }
            OrderFulfillment.RepriceStatus status = OrderFulfillment.setPrice(parent.eco(),
                    parent.viewer().getUUID(), requestId, current.price());
            if (status != OrderFulfillment.RepriceStatus.OK) {
                if (status == OrderFulfillment.RepriceStatus.CANT_AFFORD_RAISE) {
                    failStatic(parent.viewer(), "You can't afford to reserve "
                            + EconomyCraft.formatMoney(current.price()));
                } else if (status == OrderFulfillment.RepriceStatus.REFUND_FAILED) {
                    failStatic(parent.viewer(), "Your balance is too high to receive the refund");
                } else {
                    fail("Request no longer available");
                    return;
                }
                parent.viewer().closeContainer();
                parent.backToList(parent.viewer());
                return;
            }
            String desc = describe(req);
            List<NegotiationStore.Offer> rest = parent.eco().getNegotiations()
                    .removeForTarget(NegotiationStore.Kind.ORDER, requestId);
            NegotiationEvents.notifyAccepted(parent.eco(), current.proposer(), desc, current.price());
            for (NegotiationStore.Offer other : rest) {
                if (!other.proposer().equals(current.proposer())) {
                    NegotiationEvents.notifyDeclined(parent.eco(), other.proposer(), desc, other.price());
                }
            }
            EconomySounds.success(parent.viewer());
            parent.viewer().sendSystemMessage(Component.literal("Accepted "
                            + EconomyCraft.formatMoney(current.price()) + " for " + desc
                            + " — the fulfiller was notified.")
                    .withStyle(ChatFormatting.GREEN));
            parent.viewer().closeContainer();
            parent.backToList(parent.viewer());
        }

        private void decline() {
            NegotiationStore.Offer removed = parent.eco().getNegotiations()
                    .removeOffer(NegotiationStore.Kind.ORDER, requestId, offer.proposer());
            OrderRequest req = parent.orders().getRequest(requestId);
            String desc = req == null ? "request #" + requestId : describe(req);
            if (removed != null) {
                NegotiationEvents.notifyDeclined(parent.eco(), removed.proposer(), desc, removed.price());
                EconomySounds.success(parent.viewer());
                parent.viewer().sendSystemMessage(Component.literal("Offer declined.")
                        .withStyle(ChatFormatting.GREEN));
            } else {
                EconomySounds.failure(parent.viewer());
                parent.viewer().sendSystemMessage(Component.literal("Offer no longer available.")
                        .withStyle(ChatFormatting.RED));
            }
            parent.viewer().closeContainer();
            openOffers(parent, parent.viewer(), requestId);
        }

        private void fail(String message) {
            failStatic(parent.viewer(), message);
            parent.viewer().closeContainer();
            parent.backToList(parent.viewer());
        }
    }

    private static class ClaimMenu extends CompatMenu {
        private static final Logger LOGGER = LogUtils.getLogger();
        private final EconomyManager eco;
        private final UUID owner;
        private final SimpleContainer container = new SimpleContainer(54);
        private final List<DeliveryLedger.Entry> items = new ArrayList<>();
        private int page;
        private final int navRowStart = 45;

        ClaimMenu(int id, Inventory inv, EconomyManager eco, UUID owner, int page) {
            super(MenuType.GENERIC_9x6, id);
            this.eco = eco;
            this.owner = owner;
            this.page = page;
            updatePage();
            for (int i = 0; i < 54; i++) {
                int r = i / 9;
                int c = i % 9;
                int idx = i;
                this.addSlot(new Slot(container, i, 8 + c * 18, 18 + r * 18, Section.CONTAINER) {
                    @Override public boolean mayPlace(ItemStack stack) { return false; }
                    @Override public boolean mayPickup(Player player) {
                        return isDeliverySlot(idx) && super.mayPickup(player);
                    }
                });
            }
            for (Slot slot : MenuUiSupport.playerInventorySlots(inv, 18 + 6 * 18 + 14)) {
                this.addSlot(slot);
            }
        }

        private void updatePage() {
            items.clear();
            items.addAll(eco.getDeliveries().getDeliveryEntries(owner));
            container.clearContent();
            int start = page * 45;
            int totalPages = MenuUiSupport.totalPages(items.size(), 45);
            for (int i = 0; i < 45; i++) {
                int index = start + i;
                if (index >= items.size()) break;
                container.setItem(i, items.get(index).stack());
            }

            if (items.isEmpty()) {
                container.setItem(22, MenuUiSupport.button(Items.BOOK, "Nothing waiting", ChatFormatting.YELLOW,
                        MenuUiSupport.hint("Items you buy while your inventory"),
                        MenuUiSupport.hint("is full end up here.")));
            }

            if (page > 0) container.setItem(navRowStart + 3, MenuUiSupport.prevPageButton());
            if (start + 45 < items.size()) container.setItem(navRowStart + 5, MenuUiSupport.nextPageButton());

            ServerPlayer viewer = getViewer();
            String name = MenuUiSupport.resolvePlayerName(eco.getServer(), owner);
            container.setItem(navRowStart, MenuUiSupport.createBalanceItem(eco, owner, viewer, name));
            container.setItem(navRowStart + 4, MenuUiSupport.pageIndicator(page, totalPages));
            container.setItem(navRowStart + 8, MenuUiSupport.button(Items.NETHER_STAR, "Main menu", ChatFormatting.YELLOW));

            MenuUiSupport.fillFooter(container);
        }

        private ServerPlayer getViewer() {
            return eco.getServer().getPlayerList().getPlayer(owner);
        }

        private DeliveryLedger.Entry deliveryAt(int slot) {
            int index = page * 45 + slot;
            if (index < 0 || index >= items.size()) return null;
            return items.get(index);
        }

        private int claimStack(Player player, DeliveryLedger.Entry entry) {
            if (entry == null) return 0;
            DeliveryLedger.Entry current = eco.getDeliveries().getDeliveryEntry(owner, entry.id());
            if (current == null) return 0; // gone — stale reference, do nothing

            ItemStack ledgerStack = current.stack();
            ItemStack remainder = ledgerStack.copy();
            player.getInventory().add(remainder);
            int taken = ledgerStack.getCount() - remainder.getCount();
            if (taken <= 0) return 0;

            if (remainder.isEmpty()) {
                eco.getDeliveries().removeDelivery(owner, current.id());
                DeliveryLedger.Entry stillThere = eco.getDeliveries().getDeliveryEntry(owner, current.id());
                if (stillThere != null) {
                    LOGGER.warn("[EconomyCraft] INVARIANT FAILURE: delivery {} for {} was added to "
                            + "inventory but could not be removed from the ledger — duplicate item",
                            current.id(), owner);
                }
            } else {
                ledgerStack.shrink(taken);
                eco.getDeliveries().save();
            }
            return taken;
        }

        private boolean isDeliverySlot(int slot) {
            return slot >= 0 && slot < 45 && page * 45 + slot < items.size();
        }

        @Override
        protected boolean onClick(int slot, int dragType, ClickKind kind, Player player) {
            if (slot < 0 || slot >= 54) return false;

            if (kind == ClickKind.THROW && slot < 45) {
                Slot s = this.slots.get(slot);
                if (s.hasItem() && MenuUiSupport.hasContainerContents(s.getItem())) {
                    ServerPlayer sp = (ServerPlayer) player;
                    ContainerPreviewUi.open(sp, s.getItem(), () -> OrdersUi.openClaims(sp, eco, page));
                }
                return true;
            }
            if (kind == ClickKind.PICKUP) {
                if (slot < 45) {
                    if (isDeliverySlot(slot)) {
                        DeliveryLedger.Entry entry = deliveryAt(slot);
                        if (entry != null && claimStack(player, entry) > 0) {
                            EconomySounds.itemPickedUp((ServerPlayer) player);
                            updatePage();
                        }
                    }
                    return true;
                }
                if (slot == navRowStart + 3 && page > 0) { EconomySounds.page((ServerPlayer) player); page--; updatePage(); return true; }
                if (slot == navRowStart + 5 && (page + 1) * 45 < items.size()) { EconomySounds.page((ServerPlayer) player); page++; updatePage(); return true; }
                if (slot == navRowStart + 8) {
                    EconomySounds.click((ServerPlayer) player);
                    ((ServerPlayer) player).closeContainer();
                    HubUi.open((ServerPlayer) player);
                    return true;
                }
                return true;
            }
            return kind != ClickKind.QUICK_MOVE;
        }

        @Override
        public ItemStack quickMoveStack(Player player, int idx) {
            Slot slot = this.slots.get(idx);
            if (!slot.hasItem()) return ItemStack.EMPTY;
            if (isDeliverySlot(idx)) {
                DeliveryLedger.Entry entry = deliveryAt(idx);
                if (entry == null) return ItemStack.EMPTY;
                ItemStack claimed = entry.stack().copy();
                int taken = claimStack(player, entry);
                if (taken <= 0) return ItemStack.EMPTY;

                EconomySounds.itemPickedUp((ServerPlayer) player);
                updatePage();
                return claimed.copyWithCount(taken);
            }
            return ItemStack.EMPTY;
        }
    }
}
