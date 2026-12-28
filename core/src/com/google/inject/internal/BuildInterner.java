/*
 * Copyright (C) 2026 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.inject.internal;

import com.google.inject.Binder;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Per-build interner for structural types, keys, freestanding dependencies, and
 * stack-trace/module-source metadata retained during an {@link Injector} build or {@link
 * Elements#getElements} invocation.
 */
public final class BuildInterner {
  /** Implemented by internal build components that hold an active {@link BuildInterner}. */
  public interface Owner {
    @Nullable
    BuildInterner getBuildInterner();
  }

  @Nullable private Map<Type, Type> compositeTypes;
  @Nullable private Map<TypeLiteral<?>, TypeLiteral<?>> typeLiterals;
  @Nullable private Map<Key<?>, Key<?>> keys;
  @Nullable private Map<Key<?>, Key<?>> markerInstanceKeys;
  @Nullable private IdentityHashMap<Key<?>, Dependency<?>> freestandingDependencies;
  @Nullable private Map<String, StackTraceElement> configureStackTraceElements;
  @Nullable private Map<StackTraceElement, StackTraceElement> stackTraceElements;
  @Nullable private Object spiSourceInterner;

  public BuildInterner() {}

  /** Returns the active interner associated with {@code binder}, or {@code null} if none. */
  @Nullable
  public static BuildInterner forBinder(@Nullable Binder binder) {
    return binder instanceof Owner ? ((Owner) binder).getBuildInterner() : null;
  }

  /** Returns the active interner associated with {@code injector}, or {@code null} if none. */
  @Nullable
  public static BuildInterner forInjector(@Nullable Injector injector) {
    return injector instanceof Owner ? ((Owner) injector).getBuildInterner() : null;
  }

  /** Records elements for {@code modules}, using {@code interner} when non-null. */
  public static List<Element> getElements(
      @Nullable BuildInterner interner, Stage stage, Iterable<? extends Module> modules) {
    return Elements.getElements(GuiceInternal.GUICE_INTERNAL, stage, modules, interner);
  }

  /**
   * Returns a freestanding nullable dependency on {@code key}, interned by canonical {@link Key}
   * identity when {@code interner} is non-null.
   */
  public static <T> Dependency<T> getDependency(@Nullable BuildInterner interner, Key<T> key) {
    if (interner == null) {
      return Dependency.get(key);
    }
    Key<T> canonicalKey = MoreTypes.canonicalizeKey(key, interner);
    return interner.internFreestandingDependency(canonicalKey, null);
  }

  @Nullable
  Type getCompositeType(Type type) {
    return compositeTypes != null ? compositeTypes.get(type) : null;
  }

  Type internCompositeType(Type type) {
    if (compositeTypes == null) {
      compositeTypes = new HashMap<>();
    }
    return intern(compositeTypes, type);
  }

  @Nullable
  @SuppressWarnings("unchecked") // typeLiterals maps TypeLiteral<T> to canonical TypeLiteral<T>
  <T> TypeLiteral<T> getCanonicalTypeLiteral(TypeLiteral<T> typeLiteral) {
    return typeLiterals != null ? (TypeLiteral<T>) typeLiterals.get(typeLiteral) : null;
  }

  @SuppressWarnings("unchecked") // typeLiterals maps TypeLiteral<T> to canonical TypeLiteral<T>
  <T> TypeLiteral<T> internCanonicalTypeLiteral(TypeLiteral<T> typeLiteral) {
    if (typeLiterals == null) {
      typeLiterals = new HashMap<>();
    }
    return (TypeLiteral<T>) intern(typeLiterals, typeLiteral);
  }

  @Nullable
  @SuppressWarnings("unchecked") // keys and markerInstanceKeys map Key<T> to canonical Key<T>
  <T> Key<T> findCanonicalKey(Key<T> key) {
    if (key.getAnnotation() == null || key.hasAttributes()) {
      return keys != null ? (Key<T>) keys.get(key) : null;
    } else if (Annotations.isMarker(key.getAnnotationType())) {
      return markerInstanceKeys != null ? (Key<T>) markerInstanceKeys.get(key) : null;
    } else {
      return null;
    }
  }

  @SuppressWarnings("unchecked") // keys and markerInstanceKeys map Key<T> to canonical Key<T>
  <T> Key<T> internCanonicalKey(Key<T> key) {
    if (key.getAnnotation() == null || key.hasAttributes()) {
      if (keys == null) {
        keys = new HashMap<>();
      }
      return (Key<T>) intern(keys, key);
    } else if (Annotations.isMarker(key.getAnnotationType())) {
      if (markerInstanceKeys == null) {
        markerInstanceKeys = new HashMap<>();
      }
      return (Key<T>) intern(markerInstanceKeys, key);
    } else {
      // Non-marker keys created via Key.withoutAttributes() compare equal across distinct
      // annotation instances while retaining getAnnotation(); leave them un-interned.
      return key;
    }
  }

  @SuppressWarnings("unchecked") // freestandingDependencies maps Key<T> to Dependency<T>
  <T> Dependency<T> internFreestandingDependency(
      Key<T> canonicalKey, @Nullable Dependency<T> candidate) {
    if (freestandingDependencies == null) {
      freestandingDependencies = new IdentityHashMap<>();
    }
    Dependency<T> existing = (Dependency<T>) freestandingDependencies.get(canonicalKey);
    if (existing != null) {
      return existing;
    }
    Dependency<T> toStore = candidate != null ? candidate : Dependency.get(canonicalKey);
    freestandingDependencies.put(canonicalKey, toStore);
    return toStore;
  }

  public StackTraceElement internConfigureStackTraceElement(String moduleClassName) {
    if (configureStackTraceElements == null) {
      configureStackTraceElements = new HashMap<>();
    }
    return configureStackTraceElements.computeIfAbsent(
        moduleClassName, name -> new StackTraceElement(name, "configure", null, -1));
  }

  public StackTraceElement internStackTraceElement(StackTraceElement element) {
    if (stackTraceElements == null) {
      stackTraceElements = new HashMap<>();
    }
    return intern(stackTraceElements, element);
  }

  @Nullable
  public Object getSpiSourceInterner() {
    return spiSourceInterner;
  }

  public void setSpiSourceInterner(Object spiSourceInterner) {
    this.spiSourceInterner = spiSourceInterner;
  }

  private static <T> T intern(Map<T, T> map, T value) {
    T existing = map.putIfAbsent(value, value);
    return existing != null ? existing : value;
  }
}
