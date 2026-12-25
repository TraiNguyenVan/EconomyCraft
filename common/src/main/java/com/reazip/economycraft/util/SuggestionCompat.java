package com.reazip.economycraft.util;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion;

import java.util.concurrent.CompletableFuture;

/**
 * Minecraft 26.4 rejects raw Brigadier lambdas passed to {@code suggests()}; providers must implement
 * {@code CustomSuggestion}. This adapts the mod's Brigadier-style suggestion lambdas into the
 * server-only form vanilla recognizes. The source of the evaluated context is the real
 * {@code CommandSourceStack} (it implements {@code SuggestionContext} on 26.4), so the unchecked
 * context cast below is sound.
 */
public final class SuggestionCompat {
    private SuggestionCompat() {}

    public interface Provider {
        CompletableFuture<Suggestions> getSuggestions(CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder)
                throws CommandSyntaxException;
    }

    @SuppressWarnings("unchecked")
    public static SuggestionProvider<CommandSourceStack> suggests(Provider provider) {
        ServerOnlyCustomSuggestion custom = (server, ctx, builder) ->
                provider.getSuggestions((CommandContext<CommandSourceStack>) (CommandContext<?>) ctx, builder);
        return custom.toBrigadier();
    }
}
