package com.reazip.economycraft.fabric;

import com.reazip.economycraft.util.EconomyPermissions;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class EconomyCraftFabricPermissions {
    private EconomyCraftFabricPermissions() {}

    public static void install() {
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
                if (parameters.length == 3 && parameters[0].getName().equals("net.minecraft.commands.CommandSourceStack")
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
