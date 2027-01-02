package com.github.kusa233.coroutinemc.util;

import net.minecraft.core.Holder;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;

import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Read-only snapshot of the effect-map keys. The iterator's {@code remove()}
 * deletes the last visited key from the live map under the caller's lock
 * instead of from the snapshot, so vanilla {@code tickEffects} keeps working
 * unchanged against a map that other threads may be mutating concurrently.
 */
public final class EffectKeySnapshot implements Set<Holder<MobEffect>> {
    private final List<Holder<MobEffect>> keys;
    private final Map<Holder<MobEffect>, MobEffectInstance> target;
    private final Object lock;

    public EffectKeySnapshot(List<Holder<MobEffect>> keys, Map<Holder<MobEffect>, MobEffectInstance> target, Object lock) {
        this.keys = keys;
        this.target = target;
        this.lock = lock;
    }

    @Override
    public int size() {
        return keys.size();
    }

    @Override
    public boolean isEmpty() {
        return keys.isEmpty();
    }

    @Override
    public boolean contains(Object o) {
        return keys.contains(o);
    }

    @Override
    public Iterator<Holder<MobEffect>> iterator() {
        return new Iterator<>() {
            private int cursor;
            private int last = -1;

            @Override
            public boolean hasNext() {
                return cursor < keys.size();
            }

            @Override
            public Holder<MobEffect> next() {
                int index = cursor;
                if (index >= keys.size()) {
                    throw new NoSuchElementException();
                }
                last = index;
                cursor = index + 1;
                Holder<MobEffect> key = keys.get(index);
                synchronized (lock) {
                    if (!target.containsKey(key)) {
                        throw new ConcurrentModificationException();
                    }
                }
                return key;
            }

            @Override
            public void remove() {
                if (last < 0) {
                    throw new IllegalStateException();
                }
                synchronized (lock) {
                    target.remove(keys.get(last));
                }
                last = -1;
            }
        };
    }

    @Override
    public Object[] toArray() {
        return keys.toArray();
    }

    @Override
    public <T> T[] toArray(T[] a) {
        return keys.toArray(a);
    }

    @Override
    public boolean add(Holder<MobEffect> holder) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean remove(Object o) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean containsAll(Collection<?> c) {
        return keys.containsAll(c);
    }

    @Override
    public boolean addAll(Collection<? extends Holder<MobEffect>> c) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean removeAll(Collection<?> c) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void clear() {
        throw new UnsupportedOperationException();
    }
}
