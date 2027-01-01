package com.reazip.economycraft;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.LongArgument;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.logging.LogUtils;
import com.reazip.economycraft.admin.AdminUi;
import com.reazip.economycraft.negotiation.NegotiationStore;
import com.reazip.economycraft.negotiation.OffersHubUi;
import com.reazip.economycraft.util.AsyncFileWriter;
import com.reazip.economycraft.util.EconomyPaths;
import com.reazip.economycraft.util.EconomySounds;
import com.reazip.economycraft.util.ExpirationUtil;
import com.reazip.economycraft.util.EconomyPermissions;
import com.reazip.economycraft.util.EconomyPermissions.Nodes;
import com.reazip.economycraft.util.IdentityCompat;
import com.reazip.economycraft.util.ItemArgumentCompat;
import com.reazip.economycraft.util.SuggestionCompat;
import com.reazip.economycraft.util.CommandRequirement;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.GameProfileArgument;
import net.minecraft.commands.arguments.item.ItemArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import org.slf4j.Logger;

import java.util.*;
import java.util.function.Predicate;

import java.util.concurrent.CompletableFuture;
import com.reazip.economycraft.auction.AuctionListing;
import com.reazip.economycraft.auction.AuctionManager;
import com.reazip.economycraft.auction.AuctionUi;
import com.reazip.economycraft.shop.ShopUi;
import com.reazip.economycraft.orders.OrderFulfillment;
import com.reazip.economycraft.orders.OrderManager;
import com.reazip.economycraft.orders.OrderRequest;
import com.reazip.economycraft.orders.OrdersUi;
import com.reazip.economycraft.contracts.Contract;
import com.reazip.economycraft.contracts.ContractService;
import com.reazip.economycraft.contracts.ContractsUi;
import com.reazip.economycraft.tag.TagDisplayService;
import com.reazip.economycraft.tag.TagStyle;
import com.reazip.economycraft.tag.TagUi;
import com.reazip.economycraft.faction.FactionId;
import com.reazip.economycraft.profession.ProfessionId;
import com.reazip.economycraft.tax.TaxPolicy;
import com.reazip.economycraft.tax.TaxQuote;
import com.reazip.economycraft.tax.TaxScope;
import com.reazip.economycraft.util.PermissionCompat;
import com.reazip.economycraft.gossip.VillagerGossipListener;
import com.reazip.economycraft.util.TimeFormat;
import net.minecraft.world.item.ItemStack;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

import org.jetbrains.annotations.Nullable;

public final class EconomyCommands {
    private static final Logger LOGGER = LogUtils.getLogger();
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext buildContext,
                                Commands.CommandSelection selection) {
        dispatcher.register(buildRoot(
                buildContext,
                selection,
                buildAddMoney(),
                buildSetMoney(),
                buildRemoveMoney(),
                buildRemovePlayer()
        ));

        dispatcher.register(withCommandPermission(
                buildBalance().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_BALANCE));
        dispatcher.register(withCommandPermission(
                buildPay().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_PAY));
        dispatcher.register(withCommandPermission(
                SellCommand.register().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone && EconomyConfig.get().selling.enabled)),
                Nodes.COMMAND_SELL));
        registerStandalone(dispatcher, buildAuction("ah"), Nodes.COMMAND_AUCTION);
        registerStandalone(dispatcher, buildAuction("auction"), Nodes.COMMAND_AUCTION);
        registerStandalone(dispatcher, buildOffers(), Nodes.COMMAND_OFFERS);
        registerStandalone(dispatcher, buildShop(), Nodes.COMMAND_SHOP);
        dispatcher.register(withCommandPermission(
                buildOrders("orders").requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_ORDERS));
        dispatcher.register(withCommandPermission(
                buildOrders("order").requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_ORDERS));
        dispatcher.register(withCommandPermission(
                buildQuest().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_ORDERS));
        registerStandalone(dispatcher, buildContracts(), Nodes.COMMAND_CONTRACTS);
        dispatcher.register(withCommandPermission(
                buildDeliveries().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_DELIVERIES));
        dispatcher.register(withCommandPermission(
                buildDaily().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_DAILY));
        dispatcher.register(withCommandPermission(
                buildTransactions().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)), Nodes.COMMAND_TRANSACTIONS));
        registerStandalone(dispatcher, buildToll("toll"), Nodes.COMMAND_TOLL);
        registerStandalone(dispatcher, buildTag(), Nodes.COMMAND_TAG);
        dispatcher.register(withCommandPermission(
                buildJob().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone)),
                Nodes.COMMAND_TAG));
        dispatcher.register(withCommandPermission(
                buildParty().requires(CommandRequirement.create(s -> EconomyConfig.get().commands.standalone && EconomyConfig.get().factions.enabled)),
                Nodes.COMMAND_TAG));
        dispatcher.register(withCommandPermission(
                WorthCommand.register().requires(CommandRequirement.create(s ->
                        EconomyConfig.get().commands.standalone && EconomyConfig.get().selling.worthEnabled)),
                Nodes.COMMAND_WORTH));

        dispatcher.register(
                buildAddMoney().requires(CommandRequirement.create(src ->
                        EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)
                                && EconomyConfig.get().commands.standaloneAdmin
                ))
        );

        dispatcher.register(
                buildSetMoney().requires(CommandRequirement.create(src ->
                        EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)
                                && EconomyConfig.get().commands.standaloneAdmin
                ))
        );

        dispatcher.register(
                buildRemoveMoney().requires(CommandRequirement.create(src ->
                        EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)
                                && EconomyConfig.get().commands.standaloneAdmin
                ))
        );

        dispatcher.register(
                buildRemovePlayer().requires(CommandRequirement.create(src ->
                        EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)
                                && EconomyConfig.get().commands.standaloneAdmin
                ))
        );

        dispatcher.register(
                buildGossip().requires(CommandRequirement.create(src ->
                        EconomyConfig.get().commands.standaloneAdmin && EconomyPermissions.hasAnyAdmin(src)
                ))
        );

    }

    private static void registerStandalone(CommandDispatcher<CommandSourceStack> dispatcher,
                                           LiteralArgumentBuilder<CommandSourceStack> command, String node) {
        // Captured before requires() overwrites the builder's requirement; reading it lazily inside
        // the lambda would recurse into the wrapper itself (StackOverflowError on first evaluation).
        Predicate<CommandSourceStack> previous = command.getRequirement();
        command.requires(CommandRequirement.create(src ->
                previous.test(src)
                        && EconomyPermissions.checkCommand(src, node)
                        && EconomyConfig.get().commands.standalone));
        dispatcher.register(command);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> withCommandPermission(
            LiteralArgumentBuilder<CommandSourceStack> command, String node) {
        Predicate<CommandSourceStack> previous = command.getRequirement();
        command.requires(CommandRequirement.create(src ->
                previous.test(src) && EconomyPermissions.checkCommand(src, node)));
        return command;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildRoot(
            CommandBuildContext buildContext,
            Commands.CommandSelection selection,
            LiteralArgumentBuilder<CommandSourceStack> addMoney,
            LiteralArgumentBuilder<CommandSourceStack> setMoney,
            LiteralArgumentBuilder<CommandSourceStack> removeMoney,
            LiteralArgumentBuilder<CommandSourceStack> removePlayer
    ) {
        LiteralArgumentBuilder<CommandSourceStack> root = literal("eco");

        root.executes(ctx -> openHub(ctx.getSource()));
        root.then(literal("menu")
                .requires(CommandRequirement.create(src -> EconomyPermissions.checkCommand(src, Nodes.COMMAND_MENU)))
                .executes(ctx -> openHub(ctx.getSource())));
        root.then(literal("admin").requires(CommandRequirement.create(EconomyPermissions::hasAnyAdmin))
                .executes(ctx -> openAdmin(ctx.getSource())));

        root.then(withCommandPermission(buildBalance(), Nodes.COMMAND_BALANCE));
        root.then(withCommandPermission(buildPay(), Nodes.COMMAND_PAY));
        root.then(withCommandPermission(
                SellCommand.register().requires(CommandRequirement.create(s -> EconomyConfig.get().selling.enabled)), Nodes.COMMAND_SELL));
        root.then(withCommandPermission(buildAuction("ah"), Nodes.COMMAND_AUCTION));
        root.then(withCommandPermission(buildAuction("auction"), Nodes.COMMAND_AUCTION));
        root.then(withCommandPermission(buildOffers(), Nodes.COMMAND_OFFERS));
        root.then(withCommandPermission(buildShop(), Nodes.COMMAND_SHOP));
        root.then(withCommandPermission(buildOrders("orders"), Nodes.COMMAND_ORDERS));
        root.then(withCommandPermission(buildOrders("order"), Nodes.COMMAND_ORDERS));
        root.then(withCommandPermission(buildQuest(), Nodes.COMMAND_ORDERS));
        root.then(withCommandPermission(buildContracts(), Nodes.COMMAND_CONTRACTS));
        root.then(withCommandPermission(buildDeliveries(), Nodes.COMMAND_DELIVERIES));
        root.then(withCommandPermission(buildDaily(), Nodes.COMMAND_DAILY));
        root.then(withCommandPermission(buildTransactions(), Nodes.COMMAND_TRANSACTIONS));
        root.then(withCommandPermission(buildToll("toll"), Nodes.COMMAND_TOLL));
        root.then(withCommandPermission(buildTag(), Nodes.COMMAND_TAG));
        root.then(withCommandPermission(buildJob(), Nodes.COMMAND_TAG));
        root.then(withCommandPermission(
                buildParty().requires(CommandRequirement.create(s -> EconomyConfig.get().factions.enabled)), Nodes.COMMAND_TAG));
        root.then(withCommandPermission(
                WorthCommand.register().requires(CommandRequirement.create(s -> EconomyConfig.get().selling.worthEnabled)), Nodes.COMMAND_WORTH));
        root.then(buildGossip().requires(CommandRequirement.create(EconomyPermissions::hasAnyAdmin)));
        root.then(buildAiPrice().requires(CommandRequirement.create(EconomyPermissions::hasAnyAdmin)));
        root.then(literal("motd").executes(ctx -> showMotd(ctx.getSource())));
        root.then(literal("reload").requires(CommandRequirement.create(EconomyPermissions::hasAnyAdmin))
                .executes(ctx -> reloadAll(ctx.getSource())));

        root.then(addMoney);
        root.then(setMoney);
        root.then(removeMoney);
        root.then(removePlayer);

        if (selection != Commands.CommandSelection.DEDICATED) {
            root.then(literal("import")
                    .requires(CommandRequirement.create(s -> EconomyCraft.canImportSharedFolder()))
                    .executes(ctx -> importSharedFolder(ctx.getSource())));
        }

        return root;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildToll(String rootName) {
        LiteralArgumentBuilder<CommandSourceStack> root = literal(rootName);
        root.then(literal("create").then(argument("fee", LongArgument.longArg(1, EconomyManager.MAX))
                .executes(ctx -> tollCommand(ctx.getSource(), "create", LongArgument.getLong(ctx,"fee")))));
        root.then(literal("set").then(argument("fee", LongArgument.longArg(1, EconomyManager.MAX))
                .executes(ctx -> tollCommand(ctx.getSource(), "set", LongArgument.getLong(ctx,"fee")))));
        root.then(literal("transfer").then(argument("player", GameProfileArgument.gameProfile())
                .executes(ctx -> transferToll(ctx.getSource(), IdentityCompat.getArgAsPlayerRefs(ctx, "player")))));
        root.then(literal("share")
                .then(literal("add").then(argument("player", GameProfileArgument.gameProfile())
                        .then(argument("percent", IntegerArgument.integer(0, 100))
                                .executes(ctx -> tollShareCommand(ctx.getSource(), "add",
                                        IdentityCompat.getArgAsPlayerRefs(ctx, "player"),
                                        IntegerArgument.getInteger(ctx, "percent"))))))
                .then(literal("set").then(argument("player", GameProfileArgument.gameProfile())
                        .then(argument("percent", IntegerArgument.integer(0, 100))
                                .executes(ctx -> tollShareCommand(ctx.getSource(), "set",
                                        IdentityCompat.getArgAsPlayerRefs(ctx, "player"),
                                        IntegerArgument.getInteger(ctx, "percent"))))))
                .then(literal("remove").then(argument("player", GameProfileArgument.gameProfile())
                        .executes(ctx -> tollShareCommand(ctx.getSource(), "remove",
                                IdentityCompat.getArgAsPlayerRefs(ctx, "player"), 0))))
                .then(literal("promote").then(argument("player", GameProfileArgument.gameProfile())
                        .executes(ctx -> tollShareCommand(ctx.getSource(), "promote",
                                IdentityCompat.getArgAsPlayerRefs(ctx, "player"), 0)))));
        root.then(literal("info").executes(ctx -> tollCommand(ctx.getSource(), "info", 0)));
        root.then(literal("remove").executes(ctx -> tollCommand(ctx.getSource(), "remove", 0)));
        return root;
    }

    private static int tollCommand(CommandSourceStack source, String action, long fee) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) { source.sendFailure(Component.literal("Only players can manage tolls.")); return 0; }
        var hit = player.pick(5.0, 1.0f, false);
        if (!(hit instanceof net.minecraft.world.phys.BlockHitResult blockHit) || hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) {
            source.sendFailure(Component.literal("Look at a block within five blocks.")); return 0;
        }
        var pos = blockHit.getBlockPos();
        String dimension = player.level().dimension().identifier().toString();
        TollManager tolls = TollManager.of(source.getServer());
        TollManager.Toll toll = tolls.get(dimension,pos);
        switch (action) {
            case "create" -> {
                if (!canModifyTollAt(player, pos)) {
                    source.sendFailure(Component.literal("You don't have permission to modify that block.")); return 0;
                }
                if (toll != null) { source.sendFailure(Component.literal("That block is already registered as a toll.")); return 0; }
                int cap = EconomyConfig.get().maxActiveTollsPerPlayer;
                if (cap > 0 && tolls.count(player.getUUID()) >= cap) { source.sendFailure(Component.literal("You have reached your active toll limit ("+cap+").")); return 0; }
                tolls.put(dimension,pos,player.getUUID(),fee);
                source.sendSuccess(() -> Component.literal("Toll created at "+pos.toShortString()+" for "+EconomyCraft.formatMoney(fee)+" net."), false);
            }
            case "set" -> {
                if (!canModifyTollAt(player, pos)) {
                    source.sendFailure(Component.literal("You don't have permission to modify that block.")); return 0;
                }
                if (toll == null || !toll.owner.equals(player.getUUID().toString())) { source.sendFailure(Component.literal("You do not own a toll at that block.")); return 0; }
                tolls.put(dimension,pos,player.getUUID(),fee);
                source.sendSuccess(() -> Component.literal("Toll fee set to "+EconomyCraft.formatMoney(fee)+" net."), false);
            }
            case "info" -> {
                if (toll == null) { source.sendFailure(Component.literal("There is no toll at that block.")); return 0; }
                source.sendSuccess(() -> Component.literal("Toll fee: "+EconomyCraft.formatMoney(toll.fee)+" net; owner: "+toll.owner), false);
            }
            case "remove" -> {
                if (!tolls.remove(dimension,pos,player.getUUID())) { source.sendFailure(Component.literal("You do not own a toll at that block.")); return 0; }
                source.sendSuccess(() -> Component.literal("Toll removed."), false);
            }
        }
        return 1;
    }

    static boolean canModifyTollAt(ServerPlayer player, net.minecraft.core.BlockPos pos) {
        return player.mayInteract(player.level(), pos)
                && !player.blockActionRestricted(player.level(), pos, player.gameMode.getGameModeForPlayer());
    }

    private static int transferToll(CommandSourceStack source, Collection<IdentityCompat.PlayerRef> targets) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) { source.sendFailure(Component.literal("Only players can transfer toll ownership.")); return 0; }
        if (targets.size() != 1) { source.sendFailure(Component.literal("Choose exactly one player.")); return 0; }
        IdentityCompat.PlayerRef target = targets.iterator().next();
        if (target.id().equals(player.getUUID())) { source.sendFailure(Component.literal("You already own this toll.")); return 0; }
        EconomyManager economy = EconomyCraft.getManager(source.getServer());
        if (!knownTollRecipient(source.getServer(), economy, target)) {
            source.sendFailure(Component.literal("That player account is not known to EconomyCraft. Choose an online player or an existing account."));
            return 0;
        }
        var hit = player.pick(5.0, 1.0f, false);
        if (!(hit instanceof net.minecraft.world.phys.BlockHitResult blockHit) || hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) {
            source.sendFailure(Component.literal("Look at a block within five blocks.")); return 0;
        }
        var pos = blockHit.getBlockPos();
        String dimension = player.level().dimension().identifier().toString();
        TollManager tolls = TollManager.of(source.getServer());
        TollManager.Toll toll = tolls.get(dimension, pos);
        if (toll == null || !toll.owner.equals(player.getUUID().toString())) {
            source.sendFailure(Component.literal("You do not own a toll at that block.")); return 0;
        }
        int cap = EconomyConfig.get().maxActiveTollsPerPlayer;
        if (cap > 0 && tolls.count(target.id()) >= cap) {
            source.sendFailure(Component.literal("That player has reached their active toll limit (" + cap + ").")); return 0;
        }
        if (!tolls.transfer(dimension, pos, player.getUUID(), target.id())) {
            source.sendFailure(Component.literal("Toll ownership could not be transferred.")); return 0;
        }
        String targetName = target.name() == null || target.name().isBlank() ? target.id().toString() : target.name();
        source.sendSuccess(() -> Component.literal("Toll ownership transferred to " + targetName + "."), false);
        return 1;
    }

    private static int tollShareCommand(CommandSourceStack source, String action,
                                        Collection<IdentityCompat.PlayerRef> targets, int percent) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) { source.sendFailure(Component.literal("Only players can manage toll shares.")); return 0; }
        if (targets.size() != 1) { source.sendFailure(Component.literal("Choose exactly one player.")); return 0; }
        IdentityCompat.PlayerRef target = targets.iterator().next();
        var hit = player.pick(5.0, 1.0f, false);
        if (!(hit instanceof net.minecraft.world.phys.BlockHitResult blockHit) || hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) {
            source.sendFailure(Component.literal("Look at a block within five blocks.")); return 0;
        }
        String dimension = player.level().dimension().identifier().toString();
        TollManager tolls = TollManager.of(source.getServer());
        TollManager.Toll toll = tolls.get(dimension, blockHit.getBlockPos());
        if (toll == null) { source.sendFailure(Component.literal("There is no toll at that block.")); return 0; }
        boolean admin = EconomyPermissions.hasAnyAdmin(player);
        if (!admin && !toll.owner.equals(player.getUUID().toString())) {
            source.sendFailure(Component.literal("You do not own a toll at that block.")); return 0;
        }
        if (!knownTollRecipient(source.getServer(), EconomyCraft.getManager(source.getServer()), target)) {
            source.sendFailure(Component.literal("That player account is not known to EconomyCraft.")); return 0;
        }
        UUID targetId = target.id();
        Map<UUID, Integer> shares = new LinkedHashMap<>(toll.recipientShares());
        switch (action) {
            case "add" -> {
                if (shares.containsKey(targetId)) { source.sendFailure(Component.literal("That player already receives a share.")); return 0; }
                int cap = EconomyConfig.get().maxTollRecipients;
                if (cap > 0 && shares.size() >= cap) { source.sendFailure(Component.literal("This toll has reached the recipient limit.")); return 0; }
                int ownerShare = shares.getOrDefault(UUID.fromString(toll.owner), 0);
                if (percent > ownerShare) { source.sendFailure(Component.literal("The primary owner has only " + ownerShare + "% available.")); return 0; }
                shares.put(UUID.fromString(toll.owner), ownerShare - percent);
                shares.put(targetId, percent);
            }
            case "set" -> {
                if (!shares.containsKey(targetId)) { source.sendFailure(Component.literal("That player is not a toll recipient.")); return 0; }
                if (!targetId.equals(UUID.fromString(toll.owner))) {
                    UUID primary = UUID.fromString(toll.owner);
                    int ownerShare = shares.getOrDefault(primary, 0);
                    int nextOwnerShare = ownerShare + shares.get(targetId) - percent;
                    if (nextOwnerShare < 0) { source.sendFailure(Component.literal("The primary owner has only " + (ownerShare + shares.get(targetId)) + "% available.")); return 0; }
                    shares.put(primary, nextOwnerShare);
                }
                shares.put(targetId, percent);
            }
            case "remove" -> {
                if (!tolls.removeRecipient(dimension, blockHit.getBlockPos(), UUID.fromString(toll.owner), targetId)) {
                    source.sendFailure(Component.literal("That player cannot be removed from this toll.")); return 0;
                }
                source.sendSuccess(() -> Component.literal("Toll recipient removed."), false); return 1;
            }
            case "promote" -> {
                if (!tolls.promote(dimension, blockHit.getBlockPos(), UUID.fromString(toll.owner), targetId)) {
                    source.sendFailure(Component.literal("That player cannot become the primary owner.")); return 0;
                }
                source.sendSuccess(() -> Component.literal("Toll primary owner promoted."), false); return 1;
            }
        }
        if (!tolls.updateShares(dimension, blockHit.getBlockPos(), UUID.fromString(toll.owner), shares)) {
            int total = shares.values().stream().mapToInt(Integer::intValue).sum();
            source.sendFailure(Component.literal("Shares must total 100%; current total is " + total + "%.")); return 0;
        }
        source.sendSuccess(() -> Component.literal("Toll share saved."), false);
        return 1;
    }

    static boolean knownTollRecipient(MinecraftServer server, EconomyManager economy, IdentityCompat.PlayerRef target) {
        return server.getPlayerList().getPlayer(target.id()) != null
                || economy.getBalances().containsKey(target.id());
    }

    private static int importSharedFolder(CommandSourceStack source) {
        MinecraftServer server = source.getServer();

        if (!EconomyPaths.hasSharedFolder(server)) {
            source.sendFailure(Component.literal("There is nothing left to import.").withStyle(ChatFormatting.RED));
            return 0;
        }

        AsyncFileWriter.flush();

        if (!EconomyPaths.importSharedFolder(server)) {
            source.sendFailure(Component.literal("Import failed. config/economycraft was left in place, so you can try again. Check the log for the reason.")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }

        EconomyCraft.reloadFromDisk(server);
        resyncCommands(server);

        source.sendSuccess(() -> Component.literal("Imported the old settings, prices and economy into this world. The old folder is now config/economycraft_imported.")
                .withStyle(ChatFormatting.GREEN), false);
        return 1;
    }

    public static void resyncCommands(MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            server.getCommands().sendCommands(player);
        }
    }

    private static int openHub(CommandSourceStack source) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can open the menu.").withStyle(ChatFormatting.RED));
            return 0;
        }
        if (!EconomyPermissions.checkCommand(source, Nodes.COMMAND_MENU)) {
            source.sendFailure(Component.literal("You don't have permission for that.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            HubUi.open(player);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open the menu for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open the menu. Check server logs."));
            return 0;
        }
    }

    private static int openAdmin(CommandSourceStack source) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can open the admin menu.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            AdminUi.open(player, EconomyCraft.getManager(source.getServer()));
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open the admin menu for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open the admin menu. Check server logs."));
            return 0;
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildBalance() {
        return literal("bal")
                .executes(ctx -> showBalance(IdentityCompat.of(ctx.getSource().getPlayerOrException()), ctx.getSource()))
                .then(argument("target", StringArgument.word())
                        .suggests(SuggestionCompat.suggests((ctx, builder) -> suggestPlayers(ctx.getSource(), builder)))
                        .executes(ctx -> showBalance(StringArgument.getString(ctx, "target"), ctx.getSource())));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildPay() {
        String payUsage = "/pay <player> <amount>";
        return literal("pay")
                .executes(ctx -> usage(ctx.getSource(), payUsage))
                .then(argument("player", StringArgument.word())
                        .suggests(SuggestionCompat.suggests((ctx, builder) -> suggestPlayers(ctx.getSource(), builder)))
                        .executes(ctx -> usage(ctx.getSource(), payUsage))
                        .then(argument("amount", StringArgument.greedyString())
                                .executes(ctx -> {
                                    Long amount = parseAmount(ctx.getSource(), StringArgument.getString(ctx, "amount"), 1, EconomyManager.maxBalance());
                                    if (amount == null) return 0;
                                    return pay(ctx.getSource().getPlayerOrException(),
                                            StringArgument.getString(ctx, "player"),
                                            amount, ctx.getSource());
                                })));
    }

    private static int usage(CommandSourceStack source, String usage) {
        source.sendFailure(Component.literal("Usage: " + usage).withStyle(ChatFormatting.RED));
        return 0;
    }

    private static @Nullable Long parseAmount(CommandSourceStack source, String raw, long min, long max) {
        Long amount = EconomyCraft.parseMoneyShort(raw);
        if (amount == null) {
            source.sendFailure(Component.literal("Invalid amount: " + raw + " (try 1000, 1.5k, 20k, 234M, ...)")
                    .withStyle(ChatFormatting.RED));
            return null;
        }
        if (amount < min || amount > max) {
            source.sendFailure(Component.literal("Amount must be between " + min + " and " + max)
                    .withStyle(ChatFormatting.RED));
            return null;
        }
        return amount;
    }

    private static int showBalance(IdentityCompat.PlayerRef target, CommandSourceStack source) {
        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        Long bal = manager.getBalance(target.id(), false);
        if (bal == null) {
            source.sendFailure(Component.literal("Unknown player").withStyle(ChatFormatting.RED));
            return 0;
        }

        ServerPlayer executor = tryGetPlayer(source);

        Component msg;
        if (executor != null && executor.getUUID().equals(target.id())) {
            msg = Component.literal("Balance: " + EconomyCraft.formatMoneyChat(bal))
                    .withStyle(ChatFormatting.YELLOW);
        } else {
            msg = Component.literal(target.name() + "'s balance: " + EconomyCraft.formatMoneyChat(bal))
                    .withStyle(ChatFormatting.YELLOW);
        }

        reply(source, executor, msg, false);

        return 1;
    }

    private static int showBalance(String targetName, CommandSourceStack source) {
        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        UUID targetId = manager.tryResolveUuidByName(targetName);
        if (targetId == null) {
            source.sendFailure(Component.literal("Unknown player").withStyle(ChatFormatting.RED));
            return 0;
        }
        if (manager.getBalance(targetId, false) == null) {
            source.sendFailure(Component.literal("Unknown player").withStyle(ChatFormatting.RED));
            return 0;
        }

        String resolvedName = manager.getBestName(targetId);
        return showBalance(new IdentityCompat.PlayerRef(targetId,
                resolvedName == null || resolvedName.isBlank() ? targetName : resolvedName), source);
    }

    private static int pay(ServerPlayer from, String target, long amount, CommandSourceStack source) {
        var server = source.getServer();
        EconomyManager manager = EconomyCraft.getManager(server);

        ServerPlayer toOnline = server.getPlayerList().getPlayerByName(target);
        UUID toId = (toOnline != null) ? toOnline.getUUID() : null;

        if (toId == null) {
            try { toId = UUID.fromString(target); } catch (IllegalArgumentException ignored) {}
        }

        if (toId == null) {
            toId = manager.tryResolveUuidByName(target);
        }

        if (toId == null) {
            EconomySounds.failure(from);
            source.sendFailure(Component.literal("Unknown player").withStyle(ChatFormatting.RED));
            return 0;
        }

        if (from.getUUID().equals(toId)) {
            EconomySounds.failure(from);
            source.sendFailure(Component.literal("You cannot pay yourself").withStyle(ChatFormatting.RED));
            return 0;
        }

        if (manager.getBalance(toId, false) == null) {
            EconomySounds.failure(from);
            source.sendFailure(Component.literal("Unknown player").withStyle(ChatFormatting.RED));
            return 0;
        }

        String displayName = toOnline != null ? IdentityCompat.of(toOnline).name() : manager.getBestName(toId);
        if (displayName == null || displayName.isBlank()) {
            EconomySounds.failure(from);
            source.sendFailure(Component.literal("Unknown player").withStyle(ChatFormatting.RED));
            return 0;
        }

        TaxQuote quote = TaxPolicy.resolve(TaxScope.TRANSACTION_PAY, amount, from.getUUID(), manager);
        long debit = quote.total();
        String detail = "Payment to " + displayName;
        var payment = manager.transferMoney(from.getUUID(), toId, debit, amount, EconomySources.PLAYER_PAYMENT, detail);
        if (payment.successful()) {

            ServerPlayer executor = tryGetPlayer(source);
            if (executor != null) EconomySounds.success(executor);

            Component msg = Component.literal("Paid " + EconomyCraft.formatMoneyChat(amount) + " to " + displayName)
                    .withStyle(ChatFormatting.GREEN);

            reply(source, executor, msg, false);

            if (toOnline != null) {
                EconomySounds.moneyReceived(toOnline);
                toOnline.sendSystemMessage(
                        Component.literal(from.getName().getString() + " sent you " + EconomyCraft.formatMoneyChat(amount))
                                .withStyle(ChatFormatting.GREEN)
                );
            }
        } else {
            EconomySounds.failure(from);
            String message = payment.status() == com.reazip.economycraft.api.v1.BalanceMutationStatus.MAX_BALANCE_EXCEEDED
                    ? "Recipient cannot receive that much money"
                    : "Not enough balance";
            source.sendFailure(Component.literal(message).withStyle(ChatFormatting.RED));
        }
        return 1;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildAddMoney() {
        return literal("addmoney").requires(CommandRequirement.create(src -> EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)))
                .then(argument("targets", GameProfileArgument.gameProfile())
                        .then(argument("amount", StringArgument.greedyString())
                                .executes(ctx -> {
                                    Long amount = parseAmount(ctx.getSource(), StringArgument.getString(ctx, "amount"), 1, EconomyManager.maxBalance());
                                    if (amount == null) return 0;
                                    return addMoney(
                                            IdentityCompat.getArgAsPlayerRefs(ctx, "targets"),
                                            amount,
                                            ctx.getSource());
                                })));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildSetMoney() {
        return literal("setmoney").requires(CommandRequirement.create(src -> EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)))
                .then(argument("targets", GameProfileArgument.gameProfile())
                        .then(argument("amount", StringArgument.greedyString())
                                .executes(ctx -> {
                                    Long amount = parseAmount(ctx.getSource(), StringArgument.getString(ctx, "amount"), 0, EconomyManager.maxBalance());
                                    if (amount == null) return 0;
                                    return setMoney(
                                            IdentityCompat.getArgAsPlayerRefs(ctx, "targets"),
                                            amount,
                                            ctx.getSource());
                                })));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildRemoveMoney() {
        return literal("removemoney").requires(CommandRequirement.create(src -> EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)))
                .then(argument("targets", GameProfileArgument.gameProfile())
                        .executes(ctx -> removeMoney(
                                IdentityCompat.getArgAsPlayerRefs(ctx, "targets"),
                                null,
                                ctx.getSource()))
                        .then(argument("amount", StringArgument.greedyString())
                                .executes(ctx -> {
                                    Long amount = parseAmount(ctx.getSource(), StringArgument.getString(ctx, "amount"), 1, EconomyManager.maxBalance());
                                    if (amount == null) return 0;
                                    return removeMoney(
                                            IdentityCompat.getArgAsPlayerRefs(ctx, "targets"),
                                            amount,
                                            ctx.getSource());
                                })));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildRemovePlayer() {
        return literal("removeplayer").requires(CommandRequirement.create(src -> EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)))
                .then(argument("targets", GameProfileArgument.gameProfile())
                        .executes(ctx -> removePlayers(
                                IdentityCompat.getArgAsPlayerRefs(ctx, "targets"),
                                ctx.getSource())));
    }

    private static int addMoney(Collection<IdentityCompat.PlayerRef> profiles, long amount, CommandSourceStack source) {
        if (profiles.isEmpty()) {
            source.sendFailure(Component.literal("No targets matched").withStyle(ChatFormatting.RED));
            return 0;
        }

        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        ServerPlayer executor = tryGetPlayer(source);

        if (profiles.size() == 1) {
            var p = profiles.iterator().next();
            var result = manager.addMoney(p.id(), amount, EconomySources.ADMIN_ADD);
            if (!result.successful()) {
                source.sendFailure(Component.literal("Could not add money: maximum balance exceeded")
                        .withStyle(ChatFormatting.RED));
                return 0;
            }

            Component msg = Component.literal(
                            "Added " + EconomyCraft.formatMoneyChat(amount) + " to " + p.name() + "'s balance.")
                    .withStyle(ChatFormatting.GREEN);

            reply(source, executor, msg, true);

            return 1;
        }

        int count = 0;
        for (var p : profiles) {
            if (manager.addMoney(p.id(), amount, EconomySources.ADMIN_ADD).successful()) count++;
        }

        if (count == 0) {
            source.sendFailure(Component.literal("Could not add money: all target balances would exceed the maximum")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }

        Component msg = Component.literal(
                        "Added " + EconomyCraft.formatMoneyChat(amount) + " to " + count + " player" + (count > 1 ? "s" : ""))
                .withStyle(ChatFormatting.GREEN);

        reply(source, executor, msg, true);

        return count;
    }

    private static int setMoney(Collection<IdentityCompat.PlayerRef> profiles, long amount, CommandSourceStack source) {
        if (profiles.isEmpty()) {
            source.sendFailure(Component.literal("No targets matched").withStyle(ChatFormatting.RED));
            return 0;
        }

        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        ServerPlayer executor = tryGetPlayer(source);

        if (profiles.size() == 1) {
            var p = profiles.iterator().next();
            manager.setMoney(p.id(), amount, EconomySources.ADMIN_SET);

            Component msg = Component.literal(
                            "Set balance of " + p.name() + " to " + EconomyCraft.formatMoneyChat(amount))
                    .withStyle(ChatFormatting.GREEN);

            reply(source, executor, msg, true);

            return 1;
        }

        for (var p : profiles) {
            manager.setMoney(p.id(), amount, EconomySources.ADMIN_SET);
        }

        int count = profiles.size();

        Component msg = Component.literal(
                        "Set balance to " + EconomyCraft.formatMoneyChat(amount) + " for " + count + " player" + (count > 1 ? "s" : ""))
                .withStyle(ChatFormatting.GREEN);

        reply(source, executor, msg, true);

        return count;
    }

    private static int removeMoney(Collection<IdentityCompat.PlayerRef> profiles, Long amount, CommandSourceStack source) {
        if (profiles.isEmpty()) {
            source.sendFailure(Component.literal("No targets matched").withStyle(ChatFormatting.RED));
            return 0;
        }

        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        ServerPlayer executor = tryGetPlayer(source);

        int success = 0;

        if (profiles.size() == 1) {
            var p = profiles.iterator().next();
            UUID id = p.id();

            if (amount == null) {
                if (manager.getBalance(id, false) == null) {
                    source.sendFailure(Component.literal(
                                    "Failed to remove all money from " + p.name() + "'s balance. Unknown player.")
                            .withStyle(ChatFormatting.RED));
                    return 1;
                }
                manager.setMoney(id, 0L, EconomySources.ADMIN_REMOVE);
                Component msg = Component.literal(
                                "Removed all money from " + p.name() + "'s balance.")
                        .withStyle(ChatFormatting.GREEN);
                reply(source, executor, msg, true);
                return 1;
            }

            if (!manager.removeMoney(id, amount, EconomySources.ADMIN_REMOVE).successful()) {
                source.sendFailure(Component.literal(
                                "Failed to remove " + EconomyCraft.formatMoneyChat(amount) + " from " + p.name() + "'s balance due to insufficient funds.")
                        .withStyle(ChatFormatting.RED));
                return 1;
            }

            Component msg = Component.literal(
                            "Successfully removed " + EconomyCraft.formatMoneyChat(amount) + " from " + p.name() + "'s balance.")
                    .withStyle(ChatFormatting.GREEN);
            reply(source, executor, msg, true);
            return 1;
        }

        for (var p : profiles) {
            UUID id = p.id();
            if (amount == null) {
                if (manager.getBalance(id, false) == null) {
                    source.sendFailure(Component.literal(
                                    "Failed to remove all money from " + p.name() + "'s balance. Unknown player.")
                            .withStyle(ChatFormatting.RED));
                    continue;
                }
                manager.setMoney(id, 0L, EconomySources.ADMIN_REMOVE);
                success++;
            } else {
                if (manager.removeMoney(id, amount, EconomySources.ADMIN_REMOVE).successful()) {
                    success++;
                } else {
                    source.sendFailure(Component.literal(
                                    "Failed to remove " + EconomyCraft.formatMoneyChat(amount) + " from " + p.name() + "'s balance due to insufficient funds.")
                            .withStyle(ChatFormatting.RED));
                }
            }
        }

        if (success > 0) {
            Component msg;
            if (amount == null) {
                msg = Component.literal(
                                "Removed all money from " + success + " player" + (success > 1 ? "s" : "") + ".")
                        .withStyle(ChatFormatting.GREEN);
            } else {
                msg = Component.literal(
                                "Successfully removed " + EconomyCraft.formatMoneyChat(amount) + " from " + success + " player" + (success > 1 ? "s" : "") + ".")
                        .withStyle(ChatFormatting.GREEN);
            }
            reply(source, executor, msg, true);
        }

        return profiles.size();
    }

    private static int removePlayers(Collection<IdentityCompat.PlayerRef> profiles, CommandSourceStack source) {
        if (profiles.isEmpty()) {
            source.sendFailure(Component.literal("No targets matched").withStyle(ChatFormatting.RED));
            return 0;
        }

        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        ServerPlayer executor = tryGetPlayer(source);

        if (profiles.size() == 1) {
            var p = profiles.iterator().next();
            manager.removePlayer(p.id());

            Component msg = Component.literal("Removed " + p.name() + " from economy")
                    .withStyle(ChatFormatting.GREEN);

            reply(source, executor, msg, true);

            return 1;
        }

        for (var p : profiles) {
            manager.removePlayer(p.id());
        }

        int count = profiles.size();

        Component msg = Component.literal(
                        "Removed " + count + " player" + (count > 1 ? "s" : "") + " from economy")
                .withStyle(ChatFormatting.GREEN);

        reply(source, executor, msg, true);

        return count;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildAuction(String command) {
        return literal(command)
                .requires(CommandRequirement.create(src -> EconomyConfig.get().auction.enabled))
                .executes(ctx -> openAuction(ctx.getSource().getPlayerOrException(), ctx.getSource()))
                .then(literal("list")
                        .executes(ctx -> usage(ctx.getSource(), "/" + command + " [list] <price> [<amount>] [<description>]"))
                        .then(argument("price", LongArgument.longArg(1, EconomyManager.MAX))
                                .executes(ctx -> listAuctionItem(ctx.getSource().getPlayerOrException(),
                                         LongArgument.getLong(ctx, "price"), -1, null,
                                         ctx.getSource()))
                                .then(argument("amount", IntegerArgument.integer(1))
                                        .executes(ctx -> listAuctionItem(ctx.getSource().getPlayerOrException(),
                                                 LongArgument.getLong(ctx, "price"),
                                                 IntegerArgument.getInteger(ctx, "amount"), null,
                                                 ctx.getSource()))
                                        .then(argument("description", StringArgument.greedyString())
                                                .executes(ctx -> listAuctionItem(ctx.getSource().getPlayerOrException(),
                                                         LongArgument.getLong(ctx, "price"),
                                                         IntegerArgument.getInteger(ctx, "amount"),
                                                         StringArgument.getString(ctx, "description"),
                                                         ctx.getSource()))))))
                .then(argument("price", LongArgument.longArg(1, EconomyManager.MAX))
                        .executes(ctx -> listAuctionItem(ctx.getSource().getPlayerOrException(),
                                 LongArgument.getLong(ctx, "price"), -1, null,
                                 ctx.getSource()))
                        .then(argument("amount", IntegerArgument.integer(1))
                                .executes(ctx -> listAuctionItem(ctx.getSource().getPlayerOrException(),
                                         LongArgument.getLong(ctx, "price"),
                                         IntegerArgument.getInteger(ctx, "amount"), null,
                                         ctx.getSource()))
                                .then(argument("description", StringArgument.greedyString())
                                        .executes(ctx -> listAuctionItem(ctx.getSource().getPlayerOrException(),
                                                 LongArgument.getLong(ctx, "price"),
                                                 IntegerArgument.getInteger(ctx, "amount"),
                                                 StringArgument.getString(ctx, "description"),
                                                 ctx.getSource())))))
                .then(literal("search")
                        .executes(ctx -> usage(ctx.getSource(), "/" + command + " search <query>"))
                        .then(argument("query", StringArgument.greedyString())
                                .executes(ctx -> searchAuction(ctx.getSource().getPlayerOrException(),
                                         StringArgument.getString(ctx, "query"),
                                         ctx.getSource()))));
    }

    private static int openAuction(ServerPlayer player, CommandSourceStack source) {
        if (!EconomyConfig.get().auction.enabled) {
            source.sendFailure(Component.literal("The auction house is disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            AuctionUi.open(player, EconomyCraft.getManager(source.getServer()).getAuctions());
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open the auction house for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open auction house. Check server logs."));
            return 0;
        }
    }

    private static int searchAuction(ServerPlayer player, String query, CommandSourceStack source) {
        if (!EconomyConfig.get().auction.enabled) {
            source.sendFailure(Component.literal("The auction house is disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            AuctionUi.openSearch(player, EconomyCraft.getManager(source.getServer()).getAuctions(), query);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to search the auction house for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open auction house. Check server logs."));
            return 0;
        }
    }

    private static int listAuctionItem(ServerPlayer player, long price, int amount, @Nullable String description, CommandSourceStack source) {
        if (!EconomyConfig.get().auction.enabled) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("The auction house is disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        if (price > EconomyManager.maxBalance()) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Price can't be more than "
                    + EconomyCraft.formatMoneyChat(EconomyManager.maxBalance()) + ".").withStyle(ChatFormatting.RED));
            return 0;
        }
        ItemStack hand = player.getMainHandItem();
        if (hand.isEmpty()) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Hold the item to list in your hand").withStyle(ChatFormatting.RED));
            return 0;
        }

        int count = amount > 0 ? amount : Math.min(hand.getCount(), hand.getMaxStackSize());
        if (count > hand.getCount()) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("You only have " + hand.getCount() + ".").withStyle(ChatFormatting.RED));
            return 0;
        }

        AuctionManager auctions = EconomyCraft.getManager(source.getServer()).getAuctions();
        if (auctions.hasReachedLimit(player.getUUID())) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("You have reached your limit of "
                    + auctions.getEffectiveLimit(player.getUUID()) + " active listing(s).").withStyle(ChatFormatting.RED));
            return 0;
        }

        String desc = description;
        if (desc != null) {
            desc = desc.replace("\r", "").replace("\n", "").trim();
            if (desc.isEmpty()) {
                desc = null;
            } else if (desc.length() > 100) {
                desc = desc.substring(0, 100);
            }
        }

        AuctionListing listing = new AuctionListing();
        listing.seller = player.getUUID();
        listing.price = price;
        listing.item = hand.copyWithCount(count);
        listing.createdAt = System.currentTimeMillis();
        listing.expiresAt = ExpirationUtil.expiresAt(listing.createdAt, EconomyConfig.get().auction.expirationHours);
        listing.description = desc;
        hand.shrink(count);
        auctions.addListing(listing);

        TaxQuote quote = TaxPolicy.quoteForSale(TaxScope.TRANSACTION_AUCTION_BUY, price, player.getUUID(),
                EconomyCraft.getManager(source.getServer()));

        Component msg = Component.literal("Listed " + count + "x " + listing.item.getHoverName().getString() + " for "
                        + EconomyCraft.formatMoney(price) + AuctionUi.buyerTaxSuffix(quote))
                .withStyle(ChatFormatting.GREEN);

        EconomySounds.success(player);
        player.sendSystemMessage(msg);

        return 1;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildShop() {
        return literal("shop")
                .requires(CommandRequirement.create(src -> EconomyConfig.get().shop.enabled))
                .executes(ctx -> openShop(ctx.getSource().getPlayerOrException(), ctx.getSource(), null))
                .then(argument("category", StringArgument.greedyString())
                        .suggests(SuggestionCompat.suggests((ctx, builder) -> suggestShopCategories(ctx.getSource(), builder)))
                        .executes(ctx -> openShop(
                                ctx.getSource().getPlayerOrException(),
                                ctx.getSource(),
                                StringArgument.getString(ctx, "category")
                        )))
                .then(literal("search")
                        .executes(ctx -> usage(ctx.getSource(), "/shop search <query>"))
                        .then(argument("query", StringArgument.greedyString())
                                .executes(ctx -> searchShop(ctx.getSource().getPlayerOrException(),
                                        StringArgument.getString(ctx, "query"),
                                        ctx.getSource()))));
    }

    private static int openShop(ServerPlayer player, CommandSourceStack source, @Nullable String category) {
        if (!EconomyConfig.get().shop.enabled) {
            source.sendFailure(Component.literal("Shop is disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        try {
            ShopUi.open(player, manager, category);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /shop for {} (category={})",
                    player.getDisplayName().getString(), category, e);
            source.sendFailure(Component.literal("Failed to open shop. Check server logs."));
            return 0;
        }
    }

    private static int searchShop(ServerPlayer player, String query, CommandSourceStack source) {
        if (!EconomyConfig.get().shop.enabled) {
            source.sendFailure(Component.literal("Shop is disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            ShopUi.openSearch(player, EconomyCraft.getManager(source.getServer()), query);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to search /shop for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open shop. Check server logs."));
            return 0;
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildOrders(String command) {
        String requestUsage = "/" + command + " request <item> <amount> <price> [<description>]";
        return literal(command)
                .executes(ctx -> openOrders(ctx.getSource().getPlayerOrException(), ctx.getSource()))
                .then(literal("request")
                        .requires(CommandRequirement.create(src -> EconomyConfig.get().orders.enabled))
                        .executes(ctx -> startOrderRequest(ctx.getSource().getPlayerOrException(), null, ctx.getSource()))
                        .then(argument("item", ItemArgument.item())
                                .executes(ctx -> startOrderRequestForItem(ctx.getSource().getPlayerOrException(),
                                        ItemArgument.getItem(ctx, "item"), ctx.getSource()))
                                .then(argument("amount", IntegerArgument.integer(1))
                                        .executes(ctx -> usage(ctx.getSource(), requestUsage))
                                        .then(argument("price", LongArgument.longArg(1))
                                                .executes(ctx -> requestItem(ctx.getSource().getPlayerOrException(),
                                                        ItemArgument.getItem(ctx, "item"),
                                                        IntegerArgument.getInteger(ctx, "amount"),
                                                        LongArgument.getLong(ctx, "price"), null,
                                                        ctx.getSource()))
                                                .then(argument("description", StringArgument.greedyString())
                                                        .executes(ctx -> requestItem(ctx.getSource().getPlayerOrException(),
                                                                ItemArgument.getItem(ctx, "item"),
                                                                IntegerArgument.getInteger(ctx, "amount"),
                                                                LongArgument.getLong(ctx, "price"),
                                                                StringArgument.getString(ctx, "description"),
                                                                ctx.getSource()))))))
                        .then(argument("query", StringArgument.greedyString())
                                .executes(ctx -> startOrderRequest(ctx.getSource().getPlayerOrException(),
                                        StringArgument.getString(ctx, "query"), ctx.getSource()))))
                .then(literal("search")
                        .requires(CommandRequirement.create(src -> EconomyConfig.get().orders.enabled))
                        .executes(ctx -> usage(ctx.getSource(), "/" + command + " search <query>"))
                        .then(argument("query", StringArgument.greedyString())
                                .executes(ctx -> searchOrders(ctx.getSource().getPlayerOrException(),
                                        StringArgument.getString(ctx, "query"),
                                        ctx.getSource()))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildQuest() {
        return literal("quest")
                .executes(ctx -> openQuest(ctx.getSource().getPlayerOrException(), ctx.getSource()));
    }

    private static int startOrderRequest(ServerPlayer player, @Nullable String query, CommandSourceStack source) {
        if (!EconomyConfig.get().orders.enabled) {
            source.sendFailure(Component.literal("Orders are disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            String trimmed = query == null || query.isBlank() ? null : query.trim();
            OrdersUi.startRequest(player, EconomyCraft.getManager(source.getServer()), trimmed);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /orders request picker for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open item picker. Check server logs."));
            return 0;
        }
    }

    private static int startOrderRequestForItem(ServerPlayer player, ItemInput input, CommandSourceStack source) {
        String query = null;
        try {
            ItemStack item = ItemArgumentCompat.createItemStack(input, 1);
            query = item.getHoverName().getString();
        } catch (CommandSyntaxException ignored) {
            // Fall through and open the unfiltered picker.
        }
        return startOrderRequest(player, query, source);
    }

    private static int openOrders(ServerPlayer player, CommandSourceStack source) {
        if (!EconomyConfig.get().orders.enabled) {
            source.sendFailure(Component.literal("Orders are disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            OrdersUi.open(player, EconomyCraft.getManager(source.getServer()));
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /orders for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open orders. Check server logs."));
            return 0;
        }
    }

    private static int openQuest(ServerPlayer player, CommandSourceStack source) {
        var quests = EconomyConfig.get().quests;
        if (quests == null || !quests.enabled) {
            source.sendFailure(Component.literal("Quests are disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        if (!EconomyConfig.get().orders.enabled) {
            source.sendFailure(Component.literal("Orders are disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            OrdersUi.openQuestBoard(player, EconomyCraft.getManager(source.getServer()));
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /quest for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open the quest board. Check server logs."));
            return 0;
        }
    }

    private static int requestItem(ServerPlayer player, ItemInput input, int amount, long price, @Nullable String description, CommandSourceStack source) {
        if (price > EconomyManager.maxBalance()) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Price can't be more than "
                    + EconomyCraft.formatMoneyChat(EconomyManager.maxBalance()) + ".").withStyle(ChatFormatting.RED));
            return 0;
        }
        ItemStack item;
        try {
            item = ItemArgumentCompat.createItemStack(input, 1);
        } catch (CommandSyntaxException e) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Invalid item").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        OrderManager orders = eco.getOrders();
        if (orders.hasReachedLimit(player.getUUID())) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("You have reached your limit of "
                    + orders.getEffectiveLimit(player.getUUID()) + " active order request(s).").withStyle(ChatFormatting.RED));
            return 0;
        }
        int maxAmount = Inventory.INVENTORY_SIZE * item.getMaxStackSize();
        if (amount > maxAmount) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Amount exceeds " + Inventory.INVENTORY_SIZE + " stacks (max " + maxAmount + ")").withStyle(ChatFormatting.RED));
            return 0;
        }

        String desc = description;
        if (desc != null) {
            desc = desc.replace("\r", "").replace("\n", "").trim();
            if (desc.isEmpty()) {
                desc = null;
            } else if (desc.length() > 100) {
                desc = desc.substring(0, 100);
            }
        }

        OrderRequest r = OrderFulfillment.createEscrowedRequest(eco, player.getUUID(), item, amount, price, desc);
        if (r == null) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("You can't afford to reserve " + EconomyCraft.formatMoneyChat(price)).withStyle(ChatFormatting.RED));
            return 0;
        }
        long tax = TaxPolicy.tax(TaxScope.TRANSACTION_ORDER, price, null, player.getUUID(), eco);

        Component msg = Component.literal("Created request for " + amount + "x " + item.getHoverName().getString() +
                (tax > 0 ? " (fulfiller receives " + EconomyCraft.formatMoney(price - tax) + ")" : ""))
                .withStyle(ChatFormatting.GREEN);
        EconomySounds.success(player);
        player.sendSystemMessage(msg);

        return 1;
    }

    /**
     * {@code /eco offers} opens the hub; {@code /eco offers ah <id>} and {@code /eco offers order
     * <id>} deep-link into one target's review screen, which is what the "Review it now" click in
     * an offer notification runs. The subcommand names match the ids the messages print
     * ("listing #12", "request #7") so a player reading one can type the other.
     */
    private static LiteralArgumentBuilder<CommandSourceStack> buildOffers() {
        return literal("offers")
                .executes(ctx -> openOffersHub(ctx.getSource(), null, 0))
                .then(literal("ah")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> openOffersHub(ctx.getSource(),
                                        NegotiationStore.Kind.AH,
                                        IntegerArgument.getInteger(ctx, "id")))))
                .then(literal("order")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> openOffersHub(ctx.getSource(),
                                        NegotiationStore.Kind.ORDER,
                                        IntegerArgument.getInteger(ctx, "id")))));
    }

    private static int openOffersHub(CommandSourceStack source, @Nullable NegotiationStore.Kind kind, int targetId) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can review price offers.")
                    .withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            if (kind == null) {
                OffersHubUi.open(player);
            } else {
                OffersHubUi.openTarget(player, kind, targetId);
            }
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open the offers hub for {}",
                    player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open price offers. Check server logs."));
            return 0;
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildDeliveries() {
        return literal("deliveries")
                .executes(ctx -> openDeliveries(ctx.getSource().getPlayerOrException(), ctx.getSource()));
    }

    private static int openDeliveries(ServerPlayer player, CommandSourceStack source) {
        OrdersUi.openClaims(player, EconomyCraft.getManager(source.getServer()));
        return 1;
    }

    private static int searchOrders(ServerPlayer player, String query, CommandSourceStack source) {
        if (!EconomyConfig.get().orders.enabled) {
            source.sendFailure(Component.literal("Orders are disabled.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            OrdersUi.openSearch(player, EconomyCraft.getManager(source.getServer()), query);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to search /orders for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open orders. Check server logs."));
            return 0;
        }
    }

    /**
     * {@code /contracts} (and {@code /eco contracts}) mirrors the Contracts UI: browsing and
     * personal lists open GUIs, while single-action subcommands run the same
     * {@link ContractService} transitions headlessly so macros and keybinds work too.
     */
    private static LiteralArgumentBuilder<CommandSourceStack> buildContracts() {
        return literal("contracts")
                .requires(CommandRequirement.create(src -> EconomyConfig.get().contractsEnabled))
                .executes(ctx -> openContracts(ctx.getSource()))
                .then(literal("mine")
                        .executes(ctx -> openMyContracts(ctx.getSource())))
                .then(literal("new")
                        .executes(ctx -> newContract(ctx.getSource())))
                .then(literal("view")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> viewContract(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "id")))))
                .then(literal("actions")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> openContractActions(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "id")))))
                .then(literal("accept")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> acceptContract(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "id")))))
                .then(literal("submit")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> submitContract(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "id"), null))
                                .then(argument("notes", StringArgument.greedyString())
                                        .executes(ctx -> submitContract(ctx.getSource(),
                                                IntegerArgument.getInteger(ctx, "id"),
                                                StringArgument.getString(ctx, "notes"))))))
                .then(literal("approve")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> approveContract(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "id")))))
                .then(literal("revise")
                        .then(argument("id", IntegerArgument.integer(1))
                                .then(argument("reason", StringArgument.greedyString())
                                        .executes(ctx -> reviseContract(ctx.getSource(),
                                                IntegerArgument.getInteger(ctx, "id"),
                                                StringArgument.getString(ctx, "reason"))))))
                .then(literal("cancel")
                        .then(argument("id", IntegerArgument.integer(1))
                                .executes(ctx -> cancelContract(ctx.getSource(),
                                        IntegerArgument.getInteger(ctx, "id")))))
                .then(literal("dispute")
                        .then(argument("id", IntegerArgument.integer(1))
                                .then(argument("reason", StringArgument.greedyString())
                                        .executes(ctx -> disputeContract(ctx.getSource(),
                                                IntegerArgument.getInteger(ctx, "id"),
                                                StringArgument.getString(ctx, "reason"))))))
                .then(literal("admin")
                        .requires(CommandRequirement.create(src -> EconomyPermissions.checkAdmin(src, Nodes.ADMIN_CONTRACTS)))
                        .then(literal("list")
                                .executes(ctx -> listContracts(ctx.getSource(), null))
                                .then(argument("status", StringArgument.word())
                                        .executes(ctx -> listContracts(ctx.getSource(),
                                                StringArgument.getString(ctx, "status")))))
                        .then(literal("resolve")
                                .then(argument("id", IntegerArgument.integer(1))
                                        .then(literal("pay")
                                                .executes(ctx -> resolveContract(ctx.getSource(),
                                                        IntegerArgument.getInteger(ctx, "id"), true)))
                                        .then(literal("refund")
                                                .executes(ctx -> resolveContract(ctx.getSource(),
                                                        IntegerArgument.getInteger(ctx, "id"), false))))));
    }

    private static int openContracts(CommandSourceStack source) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can browse contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            ContractsUi.open(player, EconomyCraft.getManager(source.getServer()));
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /contracts for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open contracts. Check server logs."));
            return 0;
        }
    }

    private static int openMyContracts(CommandSourceStack source) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can list their contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            ContractsUi.openMine(player, EconomyCraft.getManager(source.getServer()));
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /contracts mine for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open your contracts. Check server logs."));
            return 0;
        }
    }

    private static int newContract(CommandSourceStack source) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can create contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            ContractsUi.startCreate(player, EconomyCraft.getManager(source.getServer()));
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to start /contracts new for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to start contract creation. Check server logs."));
            return 0;
        }
    }

    private static int viewContract(CommandSourceStack source, int id) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can view contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            ContractsUi.openDetails(player, EconomyCraft.getManager(source.getServer()), id);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to view contract {} for {}", id, player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to view contract. Check server logs."));
            return 0;
        }
    }

    private static int openContractActions(CommandSourceStack source, int id) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can act on contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        try {
            ContractsUi.openActions(player, EconomyCraft.getManager(source.getServer()), id);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open actions for contract {} for {}", id, player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open contract actions. Check server logs."));
            return 0;
        }
    }

    private static int acceptContract(CommandSourceStack source, int id) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can accept contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        return switch (ContractService.accept(eco, player.getUUID(), id)) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Contract #" + id + " accepted. Good luck!")
                        .withStyle(ChatFormatting.GREEN), false);
                yield 1;
            }
            case NOT_OPEN -> fail(source, "That contract is no longer open.");
            case OWN_CONTRACT -> fail(source, "You can't accept your own contract.");
            case WRONG_TARGET -> fail(source, "That contract was offered to someone else.");
            case LIMIT_REACHED -> fail(source, "You have reached your active contract limit.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
            case DISABLED -> fail(source, "Contracts are disabled.");
        };
    }

    private static int submitContract(CommandSourceStack source, int id, @Nullable String notes) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can submit work.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        return switch (ContractService.submit(eco, player.getUUID(), id, notes)) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Work submitted for contract #" + id
                        + ". The requester has been notified.").withStyle(ChatFormatting.GREEN), false);
                yield 1;
            }
            case DEADLINE_MISSED -> fail(source, "The deadline passed; this contract will expire instead.");
            case NOT_CONTRACTOR -> fail(source, "Only the contractor can submit work.");
            case NOT_ACCEPTED -> fail(source, "That contract can't accept a submission right now.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
        };
    }

    private static int approveContract(CommandSourceStack source, int id) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can approve contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        ContractService.ApproveResult result = ContractService.approve(eco, player.getUUID(), id);
        return switch (result.status()) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Contract #" + id + " completed. Paid "
                        + EconomyCraft.formatMoney(result.paid())
                        + (result.tax() > 0 ? " (" + EconomyCraft.formatMoney(result.tax()) + " tax)" : "")
                        + ".").withStyle(ChatFormatting.GREEN), false);
                yield 1;
            }
            case PAYOUT_FAILED -> fail(source, "The payout failed and stays pending; it will retry automatically.");
            case NOT_SUBMITTED -> fail(source, "That contract has no submission to approve.");
            case REFUND_PENDING -> fail(source, "A refund is already in progress for that contract.");
            case NOT_REQUESTER -> fail(source, "Only the requester can approve this contract.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
        };
    }

    private static int reviseContract(CommandSourceStack source, int id, String reason) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can request revisions.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        return switch (ContractService.requestRevision(eco, player.getUUID(), id, reason)) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Revision requested for contract #" + id + ".")
                        .withStyle(ChatFormatting.GREEN), false);
                yield 1;
            }
            case REVISIONS_EXHAUSTED -> fail(source, "No revisions left; raise a dispute instead if you can't agree.");
            case INVALID_REASON -> fail(source, "Give a reason so the contractor knows what to fix.");
            case NOT_REQUESTER -> fail(source, "Only the requester can request a revision.");
            case NOT_SUBMITTED -> fail(source, "That contract has no submission to revise.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
        };
    }

    private static int cancelContract(CommandSourceStack source, int id) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can cancel contracts.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        return switch (ContractService.cancel(eco, player.getUUID(), id)) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Contract #" + id + " cancelled.")
                        .withStyle(ChatFormatting.GREEN), false);
                yield 1;
            }
            case REQUEST_SENT -> {
                source.sendSuccess(() -> Component.literal("Cancellation proposed for contract #" + id
                        + ". The other side must confirm.").withStyle(ChatFormatting.YELLOW), false);
                yield 1;
            }
            case REQUEST_PENDING -> fail(source, "A cancellation or settlement is already in progress.");
            case REFUND_FAILED -> fail(source, "The refund failed and stays pending; it will retry automatically.");
            case DISPUTED -> fail(source, "A disputed contract can only be resolved by an administrator.");
            case NOT_PARTICIPANT -> fail(source, "Only the requester or contractor can cancel this contract.");
            case NOT_CANCELLABLE -> fail(source, "That contract can't be cancelled.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
        };
    }

    private static int disputeContract(CommandSourceStack source, int id, String reason) {
        ServerPlayer player = tryGetPlayer(source);
        if (player == null) {
            source.sendFailure(Component.literal("Only players can raise disputes.").withStyle(ChatFormatting.RED));
            return 0;
        }
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        return switch (ContractService.raiseDispute(eco, player.getUUID(), id, reason)) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Contract #" + id
                        + " is disputed and frozen. An administrator will resolve it.")
                        .withStyle(ChatFormatting.YELLOW), false);
                yield 1;
            }
            case NOT_DISPUTABLE -> fail(source, "Only submitted work — or contracts out of revisions — can be disputed.");
            case INVALID_REASON -> fail(source, "Give a reason for the dispute.");
            case SETTLEMENT_PENDING -> fail(source, "A payout or refund is already in progress for this contract.");
            case NOT_PARTICIPANT -> fail(source, "Only the requester or contractor can dispute this contract.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
        };
    }

    private static int listContracts(CommandSourceStack source, @Nullable String statusFilter) {
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        Contract.Status filter = statusFilter == null ? null : Contract.Status.parse(statusFilter.toUpperCase());
        if (statusFilter != null && filter == null) {
            return fail(source, "Unknown status. Use OPEN, IN_PROGRESS, SUBMITTED, DISPUTED, COMPLETED, CANCELLED or EXPIRED.");
        }
        List<Contract> matches = new ArrayList<>();
        for (Contract c : eco.getContracts().getContracts()) {
            if (filter == null || c.status == filter) matches.add(c);
        }
        matches.sort(Comparator.comparingInt((Contract c) -> c.id).reversed());
        if (matches.isEmpty()) {
            source.sendSuccess(() -> Component.literal("No contracts"
                    + (filter == null ? "." : " with status " + filter.label + ".")), false);
            return 1;
        }
        int shown = Math.min(matches.size(), 15);
        Contract.Status shown_filter = filter;
        int total = matches.size();
        source.sendSuccess(() -> Component.literal("Contracts"
                + (shown_filter == null ? "" : " [" + shown_filter.label + "]")
                + " (" + total + "):").withStyle(ChatFormatting.GOLD), false);
        for (int i = 0; i < shown; i++) {
            Contract c = matches.get(i);
            String line = "#" + c.id + " [" + c.status.label + "] \"" + c.title + "\" "
                    + EconomyCraft.formatMoney(c.reward) + " by " + eco.getBestName(c.requester);
            source.sendSuccess(() -> Component.literal(line), false);
        }
        if (matches.size() > shown) {
            int rest = matches.size() - shown;
            source.sendSuccess(() -> Component.literal("... and " + rest + " more."), false);
        }
        return 1;
    }

    private static int resolveContract(CommandSourceStack source, int id, boolean pay) {
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        return switch (ContractService.resolveDispute(eco, source, id, pay)) {
            case OK -> {
                source.sendSuccess(() -> Component.literal("Contract #" + id + " resolved: "
                        + (pay ? "paid out to the contractor." : "refunded to the requester."))
                        .withStyle(ChatFormatting.GREEN), false);
                yield 1;
            }
            case NOT_DISPUTED -> fail(source, "Contract #" + id + " is not disputed.");
            case PAYOUT_FAILED -> fail(source, "The payout failed and stays pending; it will retry automatically.");
            case REFUND_FAILED -> fail(source, "The refund failed and stays pending; it will retry automatically.");
            case NOT_ADMIN -> fail(source, "You don't have permission to resolve disputes.");
            case NOT_FOUND -> fail(source, "Contract #" + id + " does not exist.");
        };
    }

    private static int fail(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal(message).withStyle(ChatFormatting.RED));
        return 0;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildDaily() {
        return literal("daily")
                .executes(ctx -> daily(ctx.getSource().getPlayerOrException(), ctx.getSource()));
    }

    private static int daily(ServerPlayer player, CommandSourceStack source) {
        EconomyManager manager = EconomyCraft.getManager(source.getServer());
        boolean alreadyClaimed = manager.hasClaimedDailyToday(player.getUUID());
        if (manager.claimDaily(player.getUUID())) {
            EconomySounds.dailyReward(player);
            Component msg = Component.literal("Claimed " + EconomyCraft.formatMoneyChat(EconomyConfig.get().economy.dailyReward))
                    .withStyle(ChatFormatting.GREEN);
            player.sendSystemMessage(msg);
        } else if (alreadyClaimed) {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Already claimed today").withStyle(ChatFormatting.RED));
        } else {
            EconomySounds.failure(player);
            source.sendFailure(Component.literal("Daily reward could not be added to your balance")
                    .withStyle(ChatFormatting.RED));
        }
        return 1;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildTransactions() {
        return literal("transactions")
                .executes(ctx -> openTransactions(ctx.getSource().getPlayerOrException(), ctx.getSource()));
    }

    private static int openTransactions(ServerPlayer player, CommandSourceStack source) {
        try {
            TransactionsUi.open(player);
            return 1;
        } catch (Exception e) {
            LOGGER.error("[EconomyCraft] Failed to open /transactions for {}", player.getDisplayName().getString(), e);
            source.sendFailure(Component.literal("Failed to open transactions. Check server logs."));
            return 0;
        }
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildTag() {
        return literal("tag")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    TagUi.open(player);
                    return 1;
                })
                .then(argument("player", GameProfileArgument.gameProfile())
                        .requires(CommandRequirement.create(src -> EconomyPermissions.checkAdmin(src, Nodes.ADMIN_PLAYERS)))
                        .executes(ctx -> {
                            ServerPlayer executor = tryGetPlayer(ctx.getSource());
                            EconomyManager eco = EconomyCraft.getManager(ctx.getSource().getServer());
                            TagDisplayService display = eco.getTagDisplay();
                            for (IdentityCompat.PlayerRef ref : IdentityCompat.getArgAsPlayerRefs(ctx, "player")) {
                                List<TagStyle.Tagged> tags = display.tagsOf(ref.id());
                                MutableComponent msg = Component.literal(ref.name() + "'s tags: ")
                                        .withStyle(ChatFormatting.YELLOW);
                                if (tags.isEmpty()) {
                                    msg = msg.append(Component.literal("none").withStyle(ChatFormatting.GRAY));
                                } else {
                                    for (int i = 0; i < tags.size(); i++) {
                                        if (i > 0) msg = msg.append(Component.literal(", ").withStyle(ChatFormatting.GRAY));
                                        msg = msg.append(tags.get(i).full());
                                    }
                                }
                                reply(ctx.getSource(), executor, msg, false);
                            }
                            return 1;
                        }));
    }


    private static LiteralArgumentBuilder<CommandSourceStack> buildJob() {
        LiteralArgumentBuilder<CommandSourceStack> root = literal("job")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    TagUi.openProfession(player);
                    return 1;
                })
                .then(literal("leave")
                        .executes(ctx -> {
                            ServerPlayer player = ctx.getSource().getPlayerOrException();
                            EconomyManager eco = EconomyCraft.getManager(ctx.getSource().getServer());
                            eco.getProfessions().reset(player.getUUID());
                            eco.getTagDisplay().refresh(player);
                            player.sendSystemMessage(Component.literal("Profession cleared").withStyle(ChatFormatting.YELLOW));
                            return 1;
                        }));

        for (ProfessionId p : ProfessionId.values()) {
            root.then(literal(p.name().toLowerCase(Locale.ROOT)).executes(ctx -> {
                ServerPlayer player = ctx.getSource().getPlayerOrException();
                EconomyManager eco = EconomyCraft.getManager(ctx.getSource().getServer());
                long lockout = EconomyConfig.get().professions.selectionLockoutHours;
                if (!eco.getProfessions().canChange(player.getUUID(), lockout) && !PermissionCompat.isAdmin(player)) {
                    long remaining = eco.getProfessions().remainingCooldownMillis(player.getUUID(), lockout);
                    player.sendSystemMessage(Component.literal("You cannot change profession yet. Remaining: "
                            + TimeFormat.formatDuration(remaining)).withStyle(ChatFormatting.RED));
                    return 0;
                }
                eco.getProfessions().select(player.getUUID(), p);
                eco.getTagDisplay().refresh(player);
                player.sendSystemMessage(Component.literal("Profession set to " + p.displayName()).withStyle(ChatFormatting.GREEN));
                return 1;
            }));
        }
        return root;
    }

    /**
     * {@code /eco party} — the menu (D16), a direct choice for players who already know what they want, and
     * {@code leave} to fall back to the default.
     *
     * <p>All three routes go through the same lockout check, because all three <em>are</em> a party change.
     * Leaving is not an escape hatch: spec 67 says a party cannot be changed for 30 hours, and a player who
     * could {@code leave} and immediately rejoin another party would have no lockout at all.
     */
    private static LiteralArgumentBuilder<CommandSourceStack> buildParty() {
        LiteralArgumentBuilder<CommandSourceStack> root = literal("party")
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    TagUi.openParty(player);
                    return 1;
                })
                .then(literal("leave").executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayerOrException();
                    EconomyManager eco = EconomyCraft.getManager(ctx.getSource().getServer());
                    if (!partyUnlocked(player, eco)) return 0;
                    eco.getFactions().reset(player.getUUID());
                    eco.getTagDisplay().refresh(player);
                    player.sendSystemMessage(Component.literal("Party cleared — you are back to the default, "
                                    + FactionId.defaultFaction().displayName() + ".")
                            .withStyle(ChatFormatting.YELLOW));
                    player.sendSystemMessage(Component.literal("Choosing again starts a new 30 hour lockout.")
                            .withStyle(ChatFormatting.GRAY));
                    return 1;
                }));

        for (FactionId f : FactionId.values()) {
            root.then(literal(f.key()).executes(ctx -> {
                ServerPlayer player = ctx.getSource().getPlayerOrException();
                EconomyManager eco = EconomyCraft.getManager(ctx.getSource().getServer());
                if (!partyUnlocked(player, eco)) return 0;
                eco.getFactions().select(player.getUUID(), f);
                eco.getTagDisplay().refresh(player);
                player.sendSystemMessage(Component.literal("Party set to " + f.displayName()).withStyle(ChatFormatting.GREEN));
                return 1;
            }));
        }
        return root;
    }

    /**
     * Whether the player may change party right now, telling them how long is left when they may not.
     *
     * <p>An admin is exempt so a moderator can put a player where they need to be; the same exemption already
     * applies to the profession half of the lockout.
     */
    private static boolean partyUnlocked(ServerPlayer player, EconomyManager eco) {
        long lockout = EconomyConfig.get().factions.selectionLockoutHours;
        if (eco.getFactions().canChange(player.getUUID(), lockout) || PermissionCompat.isAdmin(player)) {
            return true;
        }
        long remaining = eco.getFactions().remainingCooldownMillis(player.getUUID(), lockout);
        player.sendSystemMessage(Component.literal("You cannot change party yet. Remaining: "
                        + TimeFormat.formatDuration(remaining))
                .withStyle(ChatFormatting.RED));
        return false;
    }

    @Nullable
    private static ServerPlayer tryGetPlayer(CommandSourceStack source) {
        try {
            return source.getPlayerOrException();
        } catch (Exception e) {
            return null;
        }
    }

    private static void reply(CommandSourceStack source, @Nullable ServerPlayer executor, Component msg, boolean broadcastToOps) {
        if (executor != null) {
            executor.sendSystemMessage(msg);
        } else {
            source.sendSuccess(() -> msg, broadcastToOps);
        }
    }

    private static CompletableFuture<Suggestions> suggestPlayers(CommandSourceStack source, SuggestionsBuilder builder) {
        var server = source.getServer();
        var manager = EconomyCraft.getManager(server);
        Set<String> suggestions = new HashSet<>();

        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            suggestions.add(IdentityCompat.of(p).name());
        }

        for (UUID id : manager.getBalances().keySet()) {
            String name = manager.getBestName(id);
            if (name != null && !name.isBlank()) {
                suggestions.add(name);
            }
        }

        String typed = builder.getRemainingLowerCase();
        suggestions.stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(typed))
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .forEach(builder::suggest);
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestShopCategories(CommandSourceStack source, SuggestionsBuilder builder) {
        PriceRegistry prices = EconomyCraft.getManager(source.getServer()).getPrices();
        for (String cat : prices.buyCategories()) {
            builder.suggest(cat);
        }
        return builder.buildFuture();
    }

    /**
     * Profession names offered as tab-completion for {@code /eco gossip dialogue [profession]}.
     * These are plain profession strings, matching {@code VillagerProfile.profession()}.
     */
    private static final List<String> VILLAGER_PROFESSIONS = List.of(
            "farmer", "fisherman", "shepherd", "fletcher",
            "armorer", "weaponsmith", "toolsmith",
            "cleric", "librarian", "cartographer", "nitwit",
            "butcher", "leatherworker", "mason", "none"
    );

    private static LiteralArgumentBuilder<CommandSourceStack> buildGossip() {
        LiteralArgumentBuilder<CommandSourceStack> root = literal("gossip");

        root.executes(ctx -> showGossipStatus(ctx.getSource()));
        root.then(literal("status").executes(ctx -> showGossipStatus(ctx.getSource())));
        root.then(literal("dialogue")
                .executes(ctx -> testIndividualDialogue(ctx.getSource(), "farmer"))
                .then(argument("profession", StringArgument.word())
                        .suggests(SuggestionCompat.suggests((ctx, builder) -> {
                            for (String profession : VILLAGER_PROFESSIONS) {
                                builder.suggest(profession);
                            }
                            return builder.buildFuture();
                        }))
                        .executes(ctx -> testIndividualDialogue(ctx.getSource(), StringArgument.getString(ctx, "profession")))));
        root.then(literal("reload").executes(ctx -> reloadGossip(ctx.getSource())));
        root.then(literal("memory")
                .requires(CommandRequirement.create(EconomyPermissions::hasAnyAdmin))
                .then(literal("inspect").then(argument("villager-uuid", StringArgument.word())
                        .then(argument("player-uuid", StringArgument.word())
                                .executes(ctx -> inspectGossipMemory(ctx.getSource(),
                                        StringArgument.getString(ctx, "villager-uuid"),
                                        StringArgument.getString(ctx, "player-uuid"))))))
                .then(literal("clear").then(argument("villager-uuid", StringArgument.word())
                        .then(argument("player-uuid", StringArgument.word())
                                .executes(ctx -> clearGossipMemory(ctx.getSource(),
                                        StringArgument.getString(ctx, "villager-uuid"),
                                        StringArgument.getString(ctx, "player-uuid")))))));

        return root;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildAiPrice() {
        LiteralArgumentBuilder<CommandSourceStack> root = literal("aiprice");
        root.then(literal("run").executes(ctx -> runAiPrice(ctx.getSource())));
        root.then(literal("stop").executes(ctx -> stopAiPrice(ctx.getSource())));
        root.then(literal("status").executes(ctx -> showAiPriceStatus(ctx.getSource())));
        root.then(literal("history")
                .executes(ctx -> showAiPriceHistory(ctx.getSource(), 5))
                .then(argument("limit", IntegerArgument.integer(1, 25))
                        .executes(ctx -> showAiPriceHistory(ctx.getSource(), IntegerArgument.getInteger(ctx, "limit")))));
        root.then(literal("reset")
                .executes(ctx -> resetAiPrice(ctx.getSource(), "all"))
                .then(argument("target", StringArgument.greedyString())
                        .executes(ctx -> resetAiPrice(ctx.getSource(), StringArgument.getString(ctx, "target")))));
        return root;
    }

    private static int runAiPrice(CommandSourceStack source) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        ServerPlayer player = tryGetPlayer(source);
        boolean started = eco.getAiPricingService().runNow(source.getServer(), eco, true, outcome -> {
            ChatFormatting color = switch (outcome.status()) {
                case SUCCESS -> ChatFormatting.GREEN;
                case SKIPPED, ABORTED -> ChatFormatting.YELLOW;
                case ERROR, CIRCUIT_OPEN -> ChatFormatting.RED;
            };
            String prefix = "[EconomyCraft-AiPricing] Run #" + outcome.runId() + " " + outcome.status()
                    + (outcome.dryRun() ? " (dry-run)" : "")
                    + " [steps=" + outcome.stepsUsed()
                    + ", tokens=" + outcome.inputTokens() + "/" + outcome.outputTokens()
                    + ", changes=" + outcome.proposedChanges() + "]: ";
            reply(source, player, Component.literal(prefix + outcome.message()).withStyle(color), false);
        });
        if (started) {
            reply(source, player, Component.literal("[EconomyCraft-AiPricing] Starting agentic pricing run...")
                    .withStyle(ChatFormatting.YELLOW), false);
        }
        return started ? 1 : 0;
    }

    private static int stopAiPrice(CommandSourceStack source) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        ServerPlayer player = tryGetPlayer(source);
        boolean wasRunning = eco.getAiPricingService().requestAbort();
        if (wasRunning) {
            reply(source, player, Component.literal("[EconomyCraft-AiPricing] Abort requested; run will stop before the next step.")
                    .withStyle(ChatFormatting.YELLOW), false);
            return 1;
        }
        reply(source, player, Component.literal("[EconomyCraft-AiPricing] No AI pricing run is currently in progress.")
                .withStyle(ChatFormatting.GRAY), false);
        return 0;
    }

    private static int showAiPriceStatus(CommandSourceStack source) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        var config = EconomyConfig.get().aiPricing;
        var endpoint = config.resolveEndpoint(EconomyConfig.get().geminiGossip);
        var service = eco.getAiPricingService();
        var store = eco.getAiPriceStore();
        ServerPlayer player = tryGetPlayer(source);

        reply(source, player, Component.literal("[EconomyCraft-AiPricing] Status").withStyle(ChatFormatting.GOLD), false);
        reply(source, player, Component.literal("• Enabled: " + config.enabled()
                + " | Dry-run: " + config.dryRun()
                + " | Running: " + service.isRunning()).withStyle(ChatFormatting.GRAY), false);
        reply(source, player, Component.literal("• Model: " + endpoint.model()
                + " (" + (endpoint.openAiCompatible() ? "OpenAI-compatible" : "Gemini") + ")"
                + " | Credentials: " + (endpoint.hasCredentials() ? "configured" : "missing")).withStyle(ChatFormatting.GRAY), false);
        reply(source, player, Component.literal("• Active overrides: " + store.overrideCount()
                + " | Circuit open: " + service.isCircuitOpen()
                + " (failures: " + service.getConsecutiveFailures() + ")").withStyle(ChatFormatting.GRAY), false);

        var recent = store.getRecentRuns(1);
        if (!recent.isEmpty()) {
            var last = recent.get(0);
            reply(source, player, Component.literal("• Last run #" + last.runId() + ": " + last.status()
                    + (last.dryRun() ? " (dry-run)" : "")
                    + ", steps=" + last.stepsUsed()
                    + ", tokens=" + last.inputTokens() + "/" + last.outputTokens()
                    + ", proposals=" + last.auditCount()).withStyle(ChatFormatting.AQUA), false);
        }
        return 1;
    }

    private static int showAiPriceHistory(CommandSourceStack source, int limit) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        var store = eco.getAiPriceStore();
        var runs = store.getRecentRuns(limit);
        ServerPlayer player = tryGetPlayer(source);
        if (runs.isEmpty()) {
            reply(source, player, Component.literal("[EconomyCraft-AiPricing] No runs recorded yet.")
                    .withStyle(ChatFormatting.YELLOW), false);
            return 1;
        }
        reply(source, player, Component.literal("[EconomyCraft-AiPricing] Recent Runs (" + runs.size() + ")")
                .withStyle(ChatFormatting.GOLD), false);
        for (var run : runs) {
            String note = run.error() != null && !run.error().isBlank() ? run.error()
                    : (run.summary() != null ? run.summary() : "");
            reply(source, player, Component.literal("• #" + run.runId() + " " + run.status()
                    + (run.dryRun() ? " [dry]" : "")
                    + " steps=" + run.stepsUsed()
                    + " tokens=" + run.inputTokens() + "/" + run.outputTokens()
                    + " items=" + run.auditCount()
                    + (note.isEmpty() ? "" : " — " + note)).withStyle(ChatFormatting.GRAY), false);
            for (var audit : store.getRunAudit(run.runId())) {
                String delta = "buy " + formatNullablePrice(audit.oldBuy()) + "->" + formatNullablePrice(audit.newBuy())
                        + ", sell " + formatNullablePrice(audit.oldSell()) + "->" + formatNullablePrice(audit.newSell());
                reply(source, player, Component.literal("   " + audit.outcome() + " " + audit.marketKey()
                        + " (" + delta + ")"
                        + (audit.guardrailNote() != null ? " [" + audit.guardrailNote() + "]" : ""))
                        .withStyle(ChatFormatting.DARK_GRAY), false);
            }
        }
        return 1;
    }

    private static String formatNullablePrice(Long value) {
        return value == null ? "-" : EconomyCraft.formatMoneyChat(value);
    }

    private static int resetAiPrice(CommandSourceStack source, String target) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        EconomyManager eco = EconomyCraft.getManager(source.getServer());
        ServerPlayer player = tryGetPlayer(source);
        if (eco.getAiPricingService().isRunning()) {
            reply(source, player, Component.literal("[EconomyCraft-AiPricing] Cannot reset while an AI pricing run is in progress. Wait for it to finish or run /eco aiprice stop, then retry.")
                    .withStyle(ChatFormatting.YELLOW), false);
            return 0;
        }
        String trimmed = target == null ? "all" : target.trim();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("all")) {
            int removed = eco.getAiPriceStore().resetAll();
            reply(source, player, Component.literal("[EconomyCraft-AiPricing] Cleared " + removed
                    + " AI price override(s); prices.json baselines restored.").withStyle(ChatFormatting.GREEN), false);
            return 1;
        }
        boolean removed = eco.getAiPriceStore().resetItem(trimmed);
        if (removed) {
            reply(source, player, Component.literal("[EconomyCraft-AiPricing] Reset AI price override for " + trimmed + ".")
                    .withStyle(ChatFormatting.GREEN), false);
            return 1;
        }
        reply(source, player, Component.literal("[EconomyCraft-AiPricing] No AI price override found for " + trimmed + ".")
                .withStyle(ChatFormatting.YELLOW), false);
        return 0;
    }

    private static int inspectGossipMemory(CommandSourceStack source, String villagerText, String playerText) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        UUID villagerId = parseUuid(villagerText);
        UUID playerId = parseUuid(playerText);
        if (villagerId == null || playerId == null) {
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Both identifiers must be valid UUIDs.").withStyle(ChatFormatting.RED), false);
            return 0;
        }
        var service = VillagerGossipListener.getMemoryService();
        if (service == null) {
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Memory service is unavailable.").withStyle(ChatFormatting.RED), false);
            return 0;
        }
        service.inspectMemory(villagerId, playerId).whenComplete((inspection, error) -> source.getServer().execute(() -> {
            if (!EconomyPermissions.hasAnyAdmin(source)) return;
            if (error != null) {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Memory inspection failed.").withStyle(ChatFormatting.RED), false);
                return;
            }
            if (inspection.memory().isEmpty() && inspection.trades().isEmpty()) {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] No stored memory for that pair.").withStyle(ChatFormatting.YELLOW), false);
                return;
            }
            inspection.memory().ifPresent(memory -> reply(source, tryGetPlayer(source), Component.literal(
                    "[EconomyCraft-AI] Relationship: sentiment " + memory.sentiment() + ", interactions " + memory.interactionCount()
                            + ", last interaction " + memory.lastInteraction()).withStyle(ChatFormatting.AQUA), false));
            inspection.memory().ifPresent(memory -> memory.recentEvents().forEach(event -> reply(source, tryGetPlayer(source),
                    Component.literal("• " + event).withStyle(ChatFormatting.GRAY), false)));
            inspection.trades().forEach(trade -> reply(source, tryGetPlayer(source), Component.literal(
                    "• Historical trade: " + trade.toPromptDescription()).withStyle(ChatFormatting.GRAY), false));
        }));
        return 1;
    }

    private static int clearGossipMemory(CommandSourceStack source, String villagerText, String playerText) {
        if (!EconomyPermissions.hasAnyAdmin(source)) return 0;
        UUID villagerId = parseUuid(villagerText);
        UUID playerId = parseUuid(playerText);
        if (villagerId == null || playerId == null) {
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Both identifiers must be valid UUIDs.").withStyle(ChatFormatting.RED), false);
            return 0;
        }
        var service = VillagerGossipListener.getMemoryService();
        if (service == null) {
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Memory service is unavailable.").withStyle(ChatFormatting.RED), false);
            return 0;
        }
        service.clearMemory(villagerId, playerId).whenComplete((deleted, error) -> source.getServer().execute(() -> {
            if (!EconomyPermissions.hasAnyAdmin(source)) return;
            if (error != null) {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Memory clear failed.").withStyle(ChatFormatting.RED), false);
            } else if (deleted == 0) {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] No stored memory existed for that pair.").withStyle(ChatFormatting.YELLOW), false);
            } else {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Pair memory and trade history cleared.").withStyle(ChatFormatting.GREEN), false);
            }
        }));
        return 1;
    }

    private static @Nullable UUID parseUuid(String value) {
        try { return UUID.fromString(value); } catch (IllegalArgumentException ignored) { return null; }
    }

    private static int showGossipStatus(CommandSourceStack source) {
        var cfg = EconomyConfig.get();
        var gossipCfg = cfg != null ? cfg.geminiGossip : null;
        if (gossipCfg == null || !gossipCfg.enabled()) {
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Villager gossip is currently DISABLED in configuration.").withStyle(ChatFormatting.RED), false);
            return 1;
        }

        var client = EconomyCraft.getGossipApiClient();
        boolean circuitOpen = client != null && client.isCircuitOpen();

        reply(source, tryGetPlayer(source), Component.literal("=== EconomyCraft AI Villager Gossip ===").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD), false);
        reply(source, tryGetPlayer(source), Component.literal("• Model: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(gossipCfg.model()).withStyle(ChatFormatting.WHITE))
                .append(Component.literal(" (OpenAI-compat: " + gossipCfg.isOpenAiCompatible() + ")").withStyle(ChatFormatting.DARK_GRAY)), false);
        reply(source, tryGetPlayer(source), Component.literal("• Base URL: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(gossipCfg.baseUrl()).withStyle(ChatFormatting.WHITE)), false);
        reply(source, tryGetPlayer(source), Component.literal("• Cooldown: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(gossipCfg.cooldownMinutes() + "m").withStyle(ChatFormatting.WHITE)), false);
        reply(source, tryGetPlayer(source), Component.literal("• Circuit Breaker: ").withStyle(ChatFormatting.GRAY)
                .append(circuitOpen ? Component.literal("OPEN (30m pause)").withStyle(ChatFormatting.RED) : Component.literal("CLOSED (operational)").withStyle(ChatFormatting.GREEN)), false);
        reply(source, tryGetPlayer(source), Component.literal("• Delivery: ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal("private only (never broadcast)").withStyle(ChatFormatting.WHITE)), false);

        return 1;
    }

    private static int testIndividualDialogue(CommandSourceStack source, String professionName) {
        var client = EconomyCraft.getGossipApiClient();
        if (client == null) {
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Gossip client not active (is gossip enabled in config?)").withStyle(ChatFormatting.RED), false);
            return 0;
        }

        UUID fakeVillagerId = UUID.randomUUID();
        UUID fakePlayerId = UUID.randomUUID();
        String prof = (professionName != null && !professionName.isBlank()) ? professionName.toLowerCase(Locale.ROOT) : "farmer";

        var profile = com.reazip.economycraft.gossip.identity.VillagerSeeder.createSeededProfile(fakeVillagerId, prof, "plains", System.currentTimeMillis());
        var memory = new com.reazip.economycraft.gossip.storage.PlayerMemory(fakeVillagerId, fakePlayerId, 10, 2, 250L, System.currentTimeMillis(), List.of("Traded wheat for emeralds yesterday", "Asked about tool repairs"));

        double inflation = 7.5;
        try {
            var manager = EconomyCraft.getManager(source.getServer());
            if (manager != null) {
                inflation = manager.getDynamicPriceMultiplier();
            }
        } catch (Throwable ignored) {}

        reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Generating dialogue for " + profile.name() + " (" + prof + ")...").withStyle(ChatFormatting.YELLOW), false);

        client.generateIndividualDialogue(profile, memory, "Wealthy Merchant", inflation)
                .whenComplete((optRes, ex) -> {
                    source.getServer().execute(() -> {
                        if (ex != null || optRes == null || optRes.isEmpty()) {
                            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Dialogue generation failed (check logs or circuit breaker).").withStyle(ChatFormatting.RED), false);
                        } else {
                            var res = optRes.get();
                            Component formatted = Component.literal("<" + profile.name() + " [" + profile.profession().toUpperCase(Locale.ROOT) + "]> ")
                                    .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                                    .append(Component.literal(res.dialogue()).withStyle(ChatFormatting.WHITE))
                                    .append(Component.literal(" (sentiment_delta: " + (res.sentimentDelta() >= 0 ? "+" : "") + res.sentimentDelta() + ")").withStyle(ChatFormatting.DARK_GRAY));
                            reply(source, tryGetPlayer(source), formatted, false);
                        }
                    });
                });

        return 1;
    }

    private static int showMotd(CommandSourceStack source) {
        ServerPlayer player = tryGetPlayer(source);
        if (player != null) {
            com.reazip.economycraft.motd.MotdService.sendMotd(player);
        } else {
            com.reazip.economycraft.motd.MotdService.preview(source);
        }
        return 1;
    }

    private static int reloadAll(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        server.execute(() -> {
            EconomyCraft.reloadFromDisk(server);
            EconomyCraft.reloadGossipService(server);
            resyncCommands(server);
            reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft] Reloaded configuration from disk.").withStyle(ChatFormatting.GREEN), false);
        });
        return 1;
    }

    private static int reloadGossip(CommandSourceStack source) {
        source.getServer().execute(() -> {
            EconomyCraft.reloadGossipService(source.getServer());
            var cfg = EconomyConfig.get();
            var gossipCfg = cfg != null ? cfg.geminiGossip : null;
            if (gossipCfg != null && gossipCfg.enabled()) {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Live reloaded! Model: " + gossipCfg.model() + " (" + gossipCfg.baseUrl() + ")").withStyle(ChatFormatting.GREEN), false);
            } else {
                reply(source, tryGetPlayer(source), Component.literal("[EconomyCraft-AI] Live reloaded: Gossip is disabled.").withStyle(ChatFormatting.YELLOW), false);
            }
        });
        return 1;
    }
}
