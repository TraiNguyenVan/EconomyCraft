package com.reazip.economycraft.util;

import net.minecraft.commands.CommandSourceStack;

import java.util.function.Predicate;

/**
 * Wraps command-tree requirements in the check type recognized by Minecraft 26.4. Vanilla rejects
 * raw Brigadier predicates in {@code requires()}; each loader installs a wrapper (Fabric's
 * PermissionPredicates / NeoForge's NeoPermissionProviderCheck) that still evaluates the original
 * source-based rule at check time. Wrapping must happen exactly once, at the final {@code requires()}
 * call for a node — never compose with {@code and()} afterwards.
 */
public final class CommandRequirement {
    private CommandRequirement() {}

    public interface Wrapper {
        Predicate<CommandSourceStack> wrap(Predicate<CommandSourceStack> requirement);
    }

    private static volatile Wrapper wrapper = requirement -> requirement;

    public static void setWrapper(Wrapper newWrapper) {
        wrapper = newWrapper != null ? newWrapper : (requirement -> requirement);
    }

    public static Predicate<CommandSourceStack> create(Predicate<CommandSourceStack> requirement) {
        return wrapper.wrap(requirement);
    }
}
