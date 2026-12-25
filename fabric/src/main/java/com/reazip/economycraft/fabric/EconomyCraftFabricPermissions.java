package com.reazip.economycraft.fabric;

import com.reazip.economycraft.util.CommandRequirement;
import com.reazip.economycraft.util.EconomyPermissions;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class EconomyCraftFabricPermissions {
    private EconomyCraftFabricPermissions() {}

    public static void install() {
        CommandRequirement.setWrapper(requirement -> PermissionPredicates.custom(context -> {
            CommandSourceStack source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
            return source != null && requirement.test(source);
        }, false));
        MethodHandle check = resolveCheckHandle();
        if (check == null) return;
        EconomyPermissions.setBackend((source, node, fallback) -> {
            try {
                return (boolean) check.invoke(source, node, fallback);
            } catch (Throwable t) {
                return fallback;
            }
        });
    }

    private static MethodHandle resolveCheckHandle() {
        try {
            Class<?> permissionsClass = Class.forName("me.lucko.fabric.api.permissions.v0.Permissions");
            // Resolve the optional API without linking against its Minecraft parameter type:
            // that type is not stable across supported Minecraft releases.
            for (var method : permissionsClass.getMethods()) {
                if (!method.getName().equals("check") || method.getReturnType() != boolean.class) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters.length == 3 && parameters[0].isInterface()
                        && parameters[1] == String.class && parameters[2] == boolean.class) {
                    return MethodHandles.publicLookup().unreflect(method);
                }
            }
            return null;
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }
}
