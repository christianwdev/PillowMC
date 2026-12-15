package net.minecraft.util;

import java.io.Serializable;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Method;
import java.util.Arrays;

/**
 * Resolves exact runtime (SpecialSource-remapped) method names from compile-time
 * method references via {@link SerializedLambda}, avoiding hardcoded Mojang-mapped
 * string literals that break after obfuscation/remapping.
 */
public final class MethodNameResolver {

    private MethodNameResolver() {
    }

    @FunctionalInterface
    public interface Ref1<A, R> extends Serializable {
        R apply(A a);
    }

    @FunctionalInterface
    public interface VRef1<A> extends Serializable {
        void apply(A a);
    }

    @FunctionalInterface
    public interface Ref2<A, B, R> extends Serializable {
        R apply(A a, B b);
    }

    @FunctionalInterface
    public interface VRef2<A, B> extends Serializable {
        void apply(A a, B b);
    }

    @FunctionalInterface
    public interface Ref3<A, B, C, R> extends Serializable {
        R apply(A a, B b, C c);
    }

    @FunctionalInterface
    public interface VRef3<A, B, C> extends Serializable {
        void apply(A a, B b, C c);
    }

    @FunctionalInterface
    public interface Ref4<A, B, C, D, R> extends Serializable {
        R apply(A a, B b, C c, D d);
    }

    @FunctionalInterface
    public interface VRef4<A, B, C, D> extends Serializable {
        void apply(A a, B b, C c, D d);
    }

    @FunctionalInterface
    public interface Ref5<A, B, C, D, E, R> extends Serializable {
        R apply(A a, B b, C c, D d, E e);
    }

    @FunctionalInterface
    public interface VRef5<A, B, C, D, E> extends Serializable {
        void apply(A a, B b, C c, D d, E e);
    }

    @FunctionalInterface
    public interface Ref6<A, B, C, D, E, F, R> extends Serializable {
        R apply(A a, B b, C c, D d, E e, F f);
    }

    @FunctionalInterface
    public interface VRef6<A, B, C, D, E, F> extends Serializable {
        void apply(A a, B b, C c, D d, E e, F f);
    }

    @FunctionalInterface
    public interface Ref7<A, B, C, D, E, F, G, R> extends Serializable {
        R apply(A a, B b, C c, D d, E e, F f, G g);
    }

    @FunctionalInterface
    public interface VRef7<A, B, C, D, E, F, G> extends Serializable {
        void apply(A a, B b, C c, D d, E e, F f, G g);
    }

    @FunctionalInterface
    public interface Ref8<A, B, C, D, E, F, G, H, R> extends Serializable {
        R apply(A a, B b, C c, D d, E e, F f, G g, H h);
    }

    @FunctionalInterface
    public interface VRef8<A, B, C, D, E, F, G, H> extends Serializable {
        void apply(A a, B b, C c, D d, E e, F f, G g, H h);
    }

    @FunctionalInterface
    public interface Ref9<A, B, C, D, E, F, G, H, I, R> extends Serializable {
        R apply(A a, B b, C c, D d, E e, F f, G g, H h, I i);
    }

    @FunctionalInterface
    public interface VRef9<A, B, C, D, E, F, G, H, I> extends Serializable {
        void apply(A a, B b, C c, D d, E e, F f, G g, H h, I i);
    }

    public static String resolve(Class<?> expectedOwner, Serializable ref, Class<?>... paramTypes) {
        if (expectedOwner == null || ref == null) {
            throw new IllegalArgumentException("expectedOwner and ref must be non-null");
        }
        final SerializedLambda sl;
        try {
            Method writeReplace = ref.getClass().getDeclaredMethod("writeReplace");
            writeReplace.setAccessible(true);
            Object replaced = writeReplace.invoke(ref);
            if (!(replaced instanceof SerializedLambda)) {
                throw new IllegalStateException("writeReplace() did not return SerializedLambda: " + replaced);
            }
            sl = (SerializedLambda) replaced;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to inspect SerializedLambda for " + expectedOwner.getName(), e);
        }

        String name = sl.getImplMethodName();
        if (name == null || name.isEmpty() || name.startsWith("lambda$") || name.startsWith("access$")) {
            throw new IllegalStateException(
                    "Method reference for " + expectedOwner.getName() + Arrays.toString(paramTypes)
                            + " compiled to synthetic bridge '" + name + "' instead of a direct MethodHandle");
        }

        if (!methodExists(expectedOwner, name, paramTypes)) {
            throw new IllegalStateException(
                    "Resolved method " + expectedOwner.getName() + "#" + name + Arrays.toString(paramTypes)
                            + " (implClass=" + sl.getImplClass() + ", implSig=" + sl.getImplMethodSignature()
                            + ") does not exist on expected owner");
        }

        return name;
    }

    private static boolean methodExists(Class<?> owner, String name, Class<?>... paramTypes) {
        try {
            owner.getDeclaredMethod(name, paramTypes);
            return true;
        } catch (NoSuchMethodException ignored) {
        }
        try {
            owner.getMethod(name, paramTypes);
            return true;
        } catch (NoSuchMethodException ignored) {
        }
        for (Class<?> c = owner.getSuperclass(); c != null; c = c.getSuperclass()) {
            try {
                c.getDeclaredMethod(name, paramTypes);
                return true;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return false;
    }
}
