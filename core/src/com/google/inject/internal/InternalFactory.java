/*
 * Copyright (C) 2006 Google Inc.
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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.errorprone.annotations.concurrent.LazyInit;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.spi.Dependency;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * Creates objects which will be injected.
 *
 * @author crazybob@google.com (Bob Lee)
 */
abstract class InternalFactory<T> {

  /**
   * Accessed in a double checked manner and updated under the `this` lock. See {@link
   * HandleCache#getHandleAndMaybeUpdateCache(boolean, MethodHandleResult)}
   */
  private volatile HandleCache handleCache = HandleCache.EMPTY;

  /**
   * Creates an object to be injected.
   *
   * @param context of this injection
   * @param linked true if getting as a result of a linked binding
   * @throws com.google.inject.internal.InternalProvisionException if a value cannot be provided
   * @return instance that was created
   */
  abstract T get(InternalContext context, Dependency<?> dependency, boolean linked)
      throws InternalProvisionException;

  /**
   * Single-use provisioning entry point used by singleton initialization so one-shot constructor
   * and member injections (including across linked and exposed bindings) can avoid lazy FastClass
   * bytecode generation while preserving FastClass behavior for {@code @Provides} and unscoped
   * bindings.
   */
  T getSingleUse(InternalContext context, Dependency<?> dependency, boolean linked)
      throws InternalProvisionException {
    return get(context, dependency, linked);
  }

  /** Sentinel indicating a factory never produces a cacheable constant value. */
  static final Object NOT_CONSTANT = new Object();

  /** Sentinel used by invariant-caching binder factories to mark non-cacheable bindings. */
  static final Object NOT_CACHEABLE = new Object();

  /** Maximum nesting depth when checking whether composite factories are invariant. */
  static final int MAX_INVARIANT_DEPTH = 8;

  /** Common contract for cached singleton factories (both unfused and fused). */
  interface CachedSingletonFactory {
    /**
     * Returns the cached non-null singleton instance if already initialized, or {@code null} if
     * uninitialized or initialized to {@code null}.
     */
    @Nullable
    Object peekCachedNonNullValue();
  }

  /**
   * Common contract for lazy {@link Provider}s backed by a {@link CachedSingletonFactory}, allowing
   * {@link ConstantProviderInternalFactory} to unwrap initialized singleton lookup delegates
   * without allocating extra wrappers.
   */
  interface CachedSingletonProvider {
    /**
     * Returns the cached non-null singleton instance if already initialized, or {@code null} if
     * uninitialized or initialized to {@code null}.
     */
    @Nullable
    Object peekCachedNonNullValue();
  }

  /** Returns a provider for the object to be injected. */
  Provider<T> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
    return makeDefaultProvider(this, injector, dependency);
  }

  /**
   * Returns a provider for a freestanding nullable {@link Key} lookup (equivalent to {@link
   * Dependency#get(Key)}) without eagerly allocating a {@link Dependency} wrapper.
   */
  Provider<T> makeProviderForKey(InjectorImpl injector, Key<?> key) {
    return makeDefaultProvider(this, injector, key);
  }

  /**
   * Returns {@code keyOrDependency} as a {@link Dependency}, materializing a {@link Key} if needed.
   */
  static Dependency<?> toDependency(Object keyOrDependency) {
    return (keyOrDependency instanceof Dependency)
        ? (Dependency<?>) keyOrDependency
        : Dependency.get((Key<?>) keyOrDependency);
  }

  /**
   * Returns a guaranteed immutable, non-null constant value for this factory if available, {@link
   * #NOT_CONSTANT} if this factory can never be cached as a constant, or {@code null} if a
   * potentially constant value is not yet initialized (for example, an uninitialized singleton or a
   * circular proxy) and should be checked again later.
   */
  @Nullable
  Object getConstantValueIfAvailable(int remainingHops) {
    return NOT_CONSTANT;
  }

  /**
   * Returns {@code true} if this factory is guaranteed to return the exact same value on every
   * subsequent non-circular-proxy invocation once initialized, with no per-call side effects or
   * provision listeners.
   */
  boolean isInvariant(int remainingHops) {
    return false;
  }

  /**
   * Returns an already-cached non-null invariant value for this factory if available (and no
   * provision listeners are attached), or {@code null} otherwise.
   */
  @Nullable
  T peekCachedInvariantValue() {
    return null;
  }

  /**
   * Walks up to {@link #MAX_DELEGATION_HOPS} transparent delegation links from {@code factory} and
   * returns an already-cached non-null invariant value if available, or {@code null} otherwise.
   */
  @Nullable
  static <T> T peekInvariantValue(InternalFactory<? extends T> factory) {
    T cached = factory.peekCachedInvariantValue();
    if (cached != null) {
      return cached;
    } else {
      InternalFactory<?> cur = factory.getDelegatedTarget();
      for (int steps = 0; cur != null && steps < MAX_DELEGATION_HOPS; steps++) {
        @SuppressWarnings("unchecked") // Delegated factory produces a value assignable to T.
        T targetCached = (T) cur.peekCachedInvariantValue();
        if (targetCached != null) {
          return targetCached;
        }
        cur = cur.getDelegatedTarget();
      }
      return null;
    }
  }

  /**
   * Returns {@code true} if following transparent delegation hops (up to {@link
   * #MAX_DELEGATION_HOPS}) from {@code factory} reaches an {@linkplain #isInvariant(int) invariant}
   * factory.
   */
  static boolean isInvariantFactory(@Nullable InternalFactory<?> factory, int remainingHops) {
    if (remainingHops <= 0) {
      return false;
    }
    InternalFactory<?> cur = factory;
    for (int steps = 0; cur != null && steps < MAX_DELEGATION_HOPS; steps++) {
      if (cur.isInvariant(remainingHops)) {
        return true;
      }
      cur = cur.getDelegatedTarget();
    }
    return false;
  }

  /**
   * Returns {@code true} if every element injector's factory satisfies {@link #isInvariantFactory}.
   */
  static boolean areAllInvariant(SingleParameterInjector<?>[] injectors, int remainingHops) {
    if (remainingHops <= 0) {
      return false;
    }
    for (int i = 0; i < injectors.length; i++) {
      if (!isInvariantFactory(injectors[i].getFactory(), remainingHops)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns {@code true} if {@code value} provisioned by {@code factory} is safe to publish inside
   * a cached invariant collection or {@code Optional}. Rejects direct circular proxies as well as
   * values returned by nested invariant-caching factories that declined to publish their own cache.
   */
  @SuppressWarnings(
      "ReferenceEquality") // Intentional identity check against cached invariant value.
  static boolean isPublishedInvariantValue(
      @Nullable InternalFactory<?> factory, @Nullable Object value) {
    if (value != null && BytecodeGen.isCircularProxy(value)) {
      return false;
    }
    InternalFactory<?> cur = factory;
    for (int steps = 0; cur != null && steps < MAX_DELEGATION_HOPS; steps++) {
      if (cur instanceof ConstantFactory || cur instanceof CachedSingletonFactory) {
        return true;
      } else {
        Object cached = cur.peekCachedInvariantValue();
        if (cached != null) {
          return cached == value;
        }
      }
      cur = cur.getDelegatedTarget();
    }
    return false;
  }

  /**
   * Returns the immediate target factory if this factory is a transparent delegator (no provision
   * listeners and no side effects beyond adding {@link #getDelegatedHopSource()} on error), or
   * {@code null} otherwise.
   */
  @Nullable
  InternalFactory<? extends T> getDelegatedTarget() {
    return null;
  }

  /**
   * Returns the error source this delegator adds when unwinding an {@link
   * InternalProvisionException}, or {@code null} if none.
   */
  @Nullable
  Object getDelegatedHopSource() {
    return null;
  }

  /**
   * Returns the method handle for the object to be injected.
   *
   * <p>The signature of the method handle is {@code (InternalContext) -> T} where `T` is the type
   * of the object to be injected as determined by the {@link Dependency}.
   *
   * @param context the linkage context
   * @param linked true if getting as a result of a linked binding
   * @return the method handle for the object to be injected
   */
  final MethodHandle getHandle(LinkageContext context, boolean linked) {
    var currentCache = handleCache;
    var local = currentCache.getHandle(linked);
    if (local != null) {
      return local;
    }
    // NOTE: we do not hold a lock while actually constructing the handle, instead we atomically
    // update the handleCache using double-checked locking.  The `updateCache` methods ensure that
    // we converge quickly on a terminal state so we will method will simply ensure that we only
    // save one.  The reason for this is that the `getHandle` method can be invoked by multiple
    // threads concurrently and can be re-entrant. For a single thread the re-entrancy is managed by
    // the `LinkageContext` class but for multiple threads do not have a solution. So holding a lock
    // while constructing handles could lead to a deadlock.
    // Instead we just ensure that exactly one handle is actually stored and races instead just
    // create garbage handles.
    var result = context.makeHandle(this, linked);
    return HandleCache.getHandleAndMaybeUpdateCache(this, linked, result);
  }

  /**
   * Produce the method handle for the object to be injected.
   *
   * @param context should be propagated to delegate {@link #getHandle(LinkageContext, boolean)}
   *     calls
   * @param linked true if getting as a result of a linked binding
   * @return a {@link MethodHandleResult} containing the method handle and its cachability settings
   */
  abstract MethodHandleResult makeHandle(LinkageContext context, boolean linked);

  static MethodHandleResult makeCachable(MethodHandle methodHandle) {
    return new MethodHandleResult(methodHandle, MethodHandleResult.Cachability.ALWAYS);
  }

  static MethodHandleResult makeCachableOnLinkedSetting(MethodHandle methodHandle) {
    return new MethodHandleResult(methodHandle, MethodHandleResult.Cachability.ON_LINKED_SETTING);
  }

  static MethodHandleResult makeUncachable(MethodHandle methodHandle) {
    return new MethodHandleResult(methodHandle, MethodHandleResult.Cachability.NEVER);
  }

  static final class MethodHandleResult {
    static enum Cachability {
      ALWAYS,
      ON_LINKED_SETTING,
      NEVER,
    }

    final MethodHandle methodHandle;
    final Cachability cachability;

    private MethodHandleResult(MethodHandle methodHandle, Cachability cachability) {
      this.methodHandle = methodHandle;
      this.cachability = cachability;
    }
  }

  private static final int MAX_DELEGATION_HOPS = 32;

  /**
   * Result of walking a transparent delegation chain up to {@link #MAX_DELEGATION_HOPS} hops. Hop
   * sources are recorded in outer-to-inner order and reversed lazily only when a direct provider
   * needs them for error unwinding.
   */
  private static final class DelegationChain {
    final InternalFactory<?> terminal;
    final int steps;
    @Nullable private final Object firstHopSource;
    @Nullable private final Object[] extraHopSources;
    private final int sourceCount;

    DelegationChain(
        InternalFactory<?> terminal,
        int steps,
        @Nullable Object firstHopSource,
        @Nullable Object[] extraHopSources,
        int sourceCount) {
      this.terminal = terminal;
      this.steps = steps;
      this.firstHopSource = firstHopSource;
      this.extraHopSources = extraHopSources;
      this.sourceCount = sourceCount;
    }

    /** Returns recorded hop sources in inner-to-outer unwinding order, or {@code null} if empty. */
    @Nullable
    Object[] reverseHopSources() {
      if (sourceCount == 0) {
        return null;
      } else if (sourceCount == 1) {
        return new Object[] {firstHopSource};
      } else {
        Object[] reversed = new Object[sourceCount];
        for (int i = 0; i < sourceCount; i++) {
          reversed[i] = extraHopSources[sourceCount - 1 - i];
        }
        return reversed;
      }
    }
  }

  private static DelegationChain walkDelegationChain(InternalFactory<?> start) {
    InternalFactory<?> cur = start;
    Object firstHopSource = null;
    Object[] extraHopSources = null;
    int sourceCount = 0;
    int steps = 0;
    while (steps < MAX_DELEGATION_HOPS) {
      InternalFactory<?> next = cur.getDelegatedTarget();
      if (next == null) {
        break;
      }
      Object hopSource = cur.getDelegatedHopSource();
      if (hopSource != null) {
        if (sourceCount == 0) {
          firstHopSource = hopSource;
        } else {
          if (extraHopSources == null) {
            extraHopSources = new Object[4];
            extraHopSources[0] = firstHopSource;
          } else if (sourceCount == extraHopSources.length) {
            extraHopSources = Arrays.copyOf(extraHopSources, extraHopSources.length * 2);
          }
          extraHopSources[sourceCount] = hopSource;
        }
        sourceCount++;
      }
      cur = next;
      steps++;
    }
    return new DelegationChain(cur, steps, firstHopSource, extraHopSources, sourceCount);
  }

  private static Object wrapOptional(Object value, boolean javaOptional) {
    return javaOptional ? java.util.Optional.of(value) : com.google.common.base.Optional.of(value);
  }

  /**
   * Returns an optimized {@link Provider} for a transparent delegating factory (such as {@link
   * FactoryProxy}, {@link ExposedKeyFactory}, or {@code RealOptionalBinder.RealDirectTypeProvider})
   * by walking its delegation chain to a constant, singleton, or custom-scoped terminal factory.
   * Falls back to {@link #makeDefaultProvider} when method handles are enabled, the target is not
   * yet initialized, a cycle/depth bound is hit, or the terminal factory requires full context
   * provisioning.
   */
  static <T> Provider<T> makeDelegatingProvider(
      InternalFactory<T> start, InjectorImpl injector, Object keyOrDependency) {
    if (InternalFlags.getUseMethodHandlesOption()) {
      return makeDefaultProvider(start, injector, keyOrDependency);
    }
    DelegationChain chain = walkDelegationChain(start);
    if (chain.steps == 0 || chain.steps == MAX_DELEGATION_HOPS) {
      return makeDefaultProvider(start, injector, keyOrDependency);
    }
    InternalFactory<?> cur = chain.terminal;
    if (cur instanceof ConstantFactory) {
      @SuppressWarnings("unchecked") // terminal target of InternalFactory<T> delegation chain
      T instance = (T) ((ConstantFactory<?>) cur).getInstance();
      return makeProviderFor(instance, start);
    } else if (cur instanceof CachedSingletonFactory) {
      CachedSingletonFactory singleton = (CachedSingletonFactory) cur;
      Object cached = singleton.peekCachedNonNullValue();
      if (cached != null) {
        @SuppressWarnings("unchecked") // terminal singleton instance matches T
        T instance = (T) cached;
        return makeProviderFor(instance, start);
      } else {
        return new DelegatingSingletonProvider<>(singleton, start, injector, keyOrDependency);
      }
    } else if (cur.isInvariant(MAX_INVARIANT_DEPTH)) {
      Object cached = cur.peekCachedInvariantValue();
      if (cached != null) {
        @SuppressWarnings("unchecked") // Terminal factory produces T.
        T instance = (T) cached;
        return makeProviderFor(instance, start);
      } else {
        return new DelegatingInvariantProvider<>(cur, start, injector, keyOrDependency);
      }
    } else if (cur instanceof InternalFactoryToScopedProviderAdapter.ForCustomScope) {
      boolean isKey = keyOrDependency instanceof Key;
      if (isKey
          || (((Dependency<?>) keyOrDependency).getInjectionPoint() == null
              && ((Dependency<?>) keyOrDependency).isNullable())) {
        @SuppressWarnings("unchecked") // terminal scoped factory produces assignable T
        InternalFactoryToScopedProviderAdapter.ForCustomScope<T> scoped =
            (InternalFactoryToScopedProviderAdapter.ForCustomScope<T>) cur;
        Key<?> depKey =
            isKey ? (Key<?>) keyOrDependency : ((Dependency<?>) keyOrDependency).getKey();
        if (scoped.canUseDirectProvider(injector, depKey)) {
          return scoped.makeScopedDirectProvider(keyOrDependency, chain.reverseHopSources(), start);
        }
      }
    }
    return makeDefaultProvider(start, injector, keyOrDependency);
  }

  /**
   * Returns an optimized {@link Provider} for {@code OptionalBinder}'s {@code
   * java.util.Optional<T>} and {@code com.google.common.base.Optional<T>} factories by walking the
   * target factory chain to a constant, singleton, or custom-scoped terminal factory.
   */
  static <T, O> Provider<O> makeDelegatingOptionalProvider(
      InternalFactory<O> start,
      InternalFactory<? extends T> target,
      InjectorImpl injector,
      Object keyOrDependency,
      Dependency<?> targetDependency,
      boolean javaOptional) {
    if (InternalFlags.getUseMethodHandlesOption()) {
      return makeDefaultProvider(start, injector, keyOrDependency);
    }
    DelegationChain chain = walkDelegationChain(target);
    if (chain.steps == MAX_DELEGATION_HOPS) {
      return makeDefaultProvider(start, injector, keyOrDependency);
    }
    InternalFactory<?> cur = chain.terminal;
    if (cur instanceof ConstantFactory) {
      Object instance = ((ConstantFactory<?>) cur).getInstance();
      @SuppressWarnings("unchecked") // O is Optional<T> or Guava Optional<T> matching javaOptional
      O wrapped = (O) wrapOptional(instance, javaOptional);
      return makeProviderFor(wrapped, start);
    } else if (cur instanceof CachedSingletonFactory) {
      CachedSingletonFactory singleton = (CachedSingletonFactory) cur;
      Object cached = singleton.peekCachedNonNullValue();
      if (cached != null) {
        @SuppressWarnings(
            "unchecked") // O is Optional<T> or Guava Optional<T> matching javaOptional
        O wrapped = (O) wrapOptional(cached, javaOptional);
        return makeProviderFor(wrapped, start);
      } else {
        return makeInvariantCachingProvider(start, injector, keyOrDependency);
      }
    } else if (cur instanceof InternalFactoryToScopedProviderAdapter.ForCustomScope
        && targetDependency.getInjectionPoint() == null) {
      InternalFactoryToScopedProviderAdapter.ForCustomScope<?> scoped =
          (InternalFactoryToScopedProviderAdapter.ForCustomScope<?>) cur;
      if (scoped.canUseDirectProvider(injector, targetDependency.getKey())) {
        return scoped.makeScopedOptionalDirectProvider(
            keyOrDependency, targetDependency, chain.reverseHopSources(), start, javaOptional);
      }
    } else if (start.isInvariant(MAX_INVARIANT_DEPTH)) {
      return makeInvariantCachingProvider(start, injector, keyOrDependency);
    }
    return makeDefaultProvider(start, injector, keyOrDependency);
  }

  /**
   * Returns a {@link Provider} that serves {@link #peekCachedInvariantValue()} with a single
   * volatile read and zero {@link InternalContext} entry once populated, falling back to full
   * provisioning on cache miss.
   */
  static <T> Provider<T> makeInvariantCachingProvider(
      InternalFactory<T> factory, InjectorImpl injector, Object keyOrDependency) {
    if (InternalFlags.getUseMethodHandlesOption()) {
      return makeDefaultProvider(factory, injector, keyOrDependency);
    }
    T cached = factory.peekCachedInvariantValue();
    if (cached != null) {
      return makeProviderFor(cached, factory);
    } else {
      return new InvariantCachingProvider<>(factory, injector, keyOrDependency);
    }
  }

  /**
   * Returns a provider for the object to be injected using the given factory.
   *
   * <p>This delegates to the {@link #get} method.
   */
  static <T> Provider<T> makeDefaultProvider(
      InternalFactory<T> factory, InjectorImpl injector, Object keyOrDependency) {
    if (InternalFlags.getUseMethodHandlesOption()) {
      return InternalMethodHandles.makeProvider(factory, injector, toDependency(keyOrDependency));
    }
    return new DefaultProvider<>(factory, injector, keyOrDependency);
  }

  /** Returns a provider for the object to be injected, handling nullable values. */
  static <T> Provider<T> makeProviderForNullable(
      T instance, InternalFactory<T> factory, Dependency<?> dependency, Object source) {
    if (instance == null) {
      return makeProviderForNull(source, factory, dependency);
    }
    return makeProviderFor(instance, factory);
  }

  /** Returns a provider for the object to be injected, handling literal {@code null} values. */
  static <T> Provider<T> makeProviderForNull(
      Object source, InternalFactory<T> factory, Dependency<?> dependency) {
    if (dependency.isNullable()) {
      return new InstanceProvider<>(null, factory);
    }
    return new NullProvider<>(source, factory, dependency);
  }

  /** Returns a provider for the object to be injected, handling non-nullable values. */
  static <T> Provider<T> makeProviderFor(T instance, InternalFactory<T> factory) {
    checkNotNull(instance);
    return new InstanceProvider<>(instance, factory);
  }

  /**
   * Base class for {@link Provider}s that store a freestanding {@link Key} initially and promote it
   * lazily to {@link Dependency#get(Key)} on first fallback use, avoiding eager {@link Dependency}
   * allocation for providers that only hit fast paths or are never invoked.
   */
  abstract static class LazyDependencyProvider<T> implements Provider<T> {
    final InternalFactory<T> factory;
    final InjectorImpl injector;
    @LazyInit private Object keyOrDependency;

    LazyDependencyProvider(
        InternalFactory<T> factory, InjectorImpl injector, Object keyOrDependency) {
      this.factory = factory;
      this.injector = injector;
      this.keyOrDependency = keyOrDependency;
    }

    /**
     * Returns the {@link Dependency}, promoting a stored {@link Key} lazily on first call. Benign
     * concurrent races at worst publish an equal immutable {@link Dependency} (safe under JLS 17.5
     * because all {@link Dependency} fields are {@code final}).
     */
    final Dependency<?> dependency() {
      Object local = keyOrDependency;
      if (local instanceof Dependency) {
        return (Dependency<?>) local;
      } else {
        Dependency<?> dep = Dependency.get((Key<?>) local);
        keyOrDependency = dep;
        return dep;
      }
    }

    /**
     * Enters {@link InternalContext} and provisions via {@link #factory} with exact source
     * attribution.
     */
    final T provisionFromFactory() {
      Dependency<?> dependency = dependency();
      InternalContext currentContext = injector.enterContext();
      try {
        return factory.get(currentContext, dependency, /* linked= */ false);
      } catch (InternalProvisionException e) {
        throw e.addSource(dependency).toProvisionException();
      } finally {
        currentContext.close();
      }
    }

    @Override
    public String toString() {
      return factory.toString();
    }
  }

  static class DefaultProvider<T> extends LazyDependencyProvider<T> {
    DefaultProvider(InternalFactory<T> factory, InjectorImpl injector, Object keyOrDependency) {
      super(factory, injector, keyOrDependency);
    }

    @Override
    public T get() {
      return provisionFromFactory();
    }
  }

  /**
   * Provider for a delegating factory chain terminating in a {@link CachedSingletonFactory} that
   * was not yet initialized at {@code makeProvider} time. Once the terminal singleton caches a
   * non-null instance, {@link #get()} returns it with a single volatile read and zero {@link
   * InternalContext} entry; otherwise it falls back to {@link #provisionFromFactory()}.
   */
  private static final class DelegatingSingletonProvider<T> extends LazyDependencyProvider<T>
      implements CachedSingletonProvider {
    private final CachedSingletonFactory singleton;

    DelegatingSingletonProvider(
        CachedSingletonFactory singleton,
        InternalFactory<T> start,
        InjectorImpl injector,
        Object keyOrDependency) {
      super(start, injector, keyOrDependency);
      this.singleton = singleton;
    }

    @Override
    @Nullable
    public Object peekCachedNonNullValue() {
      return singleton.peekCachedNonNullValue();
    }

    @Override
    public T get() {
      Object cached = singleton.peekCachedNonNullValue();
      if (cached != null) {
        @SuppressWarnings("unchecked") // terminal singleton instance matches T
        T typed = (T) cached;
        return typed;
      } else {
        return provisionFromFactory();
      }
    }
  }

  /**
   * Provider for an invariant-caching factory (such as a singleton-only {@code MapBinder}, {@code
   * Multibinder}, {@code MultimapBinder}, or {@code OptionalBinder}) that serves the cached
   * immutable container with a single volatile read and zero {@link InternalContext} entry once
   * populated.
   */
  private static final class InvariantCachingProvider<T> extends LazyDependencyProvider<T> {
    InvariantCachingProvider(
        InternalFactory<T> factory, InjectorImpl injector, Object keyOrDependency) {
      super(factory, injector, keyOrDependency);
    }

    @Override
    public T get() {
      T cached = factory.peekCachedInvariantValue();
      if (cached != null) {
        return cached;
      } else {
        return provisionFromFactory();
      }
    }
  }

  /**
   * Provider for a delegating factory chain terminating in an invariant-caching factory (for
   * example, {@code Map<K, ? extends V>} or {@code Set<? extends T>} linked to a singleton-only
   * {@code MapBinder} or {@code Multibinder}).
   */
  private static final class DelegatingInvariantProvider<T> extends LazyDependencyProvider<T> {
    private final InternalFactory<?> terminal;

    DelegatingInvariantProvider(
        InternalFactory<?> terminal,
        InternalFactory<T> start,
        InjectorImpl injector,
        Object keyOrDependency) {
      super(start, injector, keyOrDependency);
      this.terminal = terminal;
    }

    @Override
    public T get() {
      Object cached = terminal.peekCachedInvariantValue();
      if (cached != null) {
        @SuppressWarnings("unchecked") // Terminal factory produces T.
        T typed = (T) cached;
        return typed;
      } else {
        return provisionFromFactory();
      }
    }
  }

  static class NullProvider<T> implements Provider<T> {
    private final Object source;
    private final InternalFactory<T> factory;
    private final Dependency<?> dependency;

    NullProvider(Object source, InternalFactory<T> factory, Dependency<?> dependency) {
      this.source = source;
      this.factory = factory;
      this.dependency = dependency;
    }

    @Override
    public T get() {
      try {
        InternalProvisionException.onNullInjectedIntoNonNullableDependency(source, dependency);
        return null;
      } catch (InternalProvisionException e) {
        throw e.addSource(dependency).toProvisionException();
      }
    }

    @Override
    public String toString() {
      return factory.toString();
    }
  }

  static class InstanceProvider<T> implements Provider<T> {
    private final T instance;
    private final InternalFactory<T> factory;

    InstanceProvider(T instance, InternalFactory<T> factory) {
      this.instance = instance;
      this.factory = factory;
    }

    @Override
    public T get() {
      return instance;
    }

    @Override
    public String toString() {
      return factory.toString();
    }
  }

  /**
   * A small latice of classes that can handle the cache transitions that may occur.
   *
   * <p>Each cache object is immutable and updates require creating new cache objects.
   */
  private abstract static class HandleCache {

    static MethodHandle getHandleAndMaybeUpdateCache(
        InternalFactory<?> factory, boolean linked, MethodHandleResult result) {
      if (result.cachability == MethodHandleResult.Cachability.NEVER) {
        return result.methodHandle;
      }

      // Update the cache under the factory lock to ensure that we pick a consistent winner.
      // NOTE: we could perform the cache updates outside of the lock and use a CAS style pattern
      // but that seems like overkill since the `updateCache` methods are very fast and simple.
      HandleCache cache;
      synchronized (factory) {
        cache = factory.handleCache.updateCache(linked, result);
        factory.handleCache = cache;
      }
      return cache.getHandle(linked);
    }

    static final HandleCache EMPTY = new EmptyCache();

    /** Returns the cached handle or `null` matching the {@code linked} setting. */
    @Nullable
    abstract MethodHandle getHandle(boolean linked);

    /**
     * Updates the cache using the given result for the {@code linked} setting.
     *
     * <p>Returns a new cache object that should be used to update the cache.
     */
    abstract HandleCache updateCache(boolean linked, MethodHandleResult result);

    /** An always empty cache, suitable for starting the cache process. */
    private static final class EmptyCache extends HandleCache {
      @Nullable
      @Override
      MethodHandle getHandle(boolean linked) {
        return null;
      }

      @Override
      HandleCache updateCache(boolean linked, MethodHandleResult result) {
        switch (result.cachability) {
          case NEVER:
            throw new IllegalArgumentException("Caller should have handled NEVER");
          case ON_LINKED_SETTING:
            return new PartialLinkedCache(linked, result.methodHandle);
          case ALWAYS:
            return new AlwaysCache(result.methodHandle);
        }
        throw new AssertionError("Unsupported cachability: " + result.cachability);
      }
    }

    /**
     * A cache that is only partially filled with a handle that is sensitive the the `{@code linked}
     * setting.
     */
    private static final class PartialLinkedCache extends HandleCache {
      private final boolean linked;
      private final MethodHandle handle;

      PartialLinkedCache(boolean linked, MethodHandle result) {
        this.linked = linked;
        this.handle = result;
      }

      @Nullable
      @Override
      MethodHandle getHandle(boolean linked) {
        return linked == this.linked ? handle : null;
      }

      @Override
      HandleCache updateCache(boolean linked, MethodHandleResult result) {
        checkArgument(
            result.cachability == MethodHandleResult.Cachability.ON_LINKED_SETTING,
            "Once a cache has transitioned to ON_LINKED_SETTING racy updates shouldn't have a"
                + " different setting, got %s",
            result.cachability);
        var thisLinked = this.linked;
        if (linked == thisLinked) {
          return this; // caller lost a race condition
        }
        if (thisLinked) {
          return new FullLinkedCache(handle, result.methodHandle);
        }
        return new FullLinkedCache(result.methodHandle, handle);
      }
    }

    /** A full cache for handles that are sensitive to the {@code linked} setting. */
    private static final class FullLinkedCache extends HandleCache {
      private final MethodHandle linkedHandle;
      private final MethodHandle notLinkedHandle;

      FullLinkedCache(MethodHandle linkedHandle, MethodHandle notLinkedHandle) {
        this.linkedHandle = linkedHandle;
        this.notLinkedHandle = notLinkedHandle;
      }

      @Override
      MethodHandle getHandle(boolean linked) {
        return linked ? linkedHandle : notLinkedHandle;
      }

      @Override
      HandleCache updateCache(boolean linked, MethodHandleResult result) {
        checkArgument(
            result.cachability == MethodHandleResult.Cachability.ON_LINKED_SETTING,
            "Once a cache has transitioned to ON_LINKED_SETTING racy updates shouldn't have a"
                + " different setting, got %s",
            result.cachability);
        // Ignore the result since we are always cachable and already cached.
        return this;
      }
    }

    /** A cache holding a handle that is not sensitive to the {@code linked} setting. */
    private static final class AlwaysCache extends HandleCache {
      private final MethodHandle handle;

      AlwaysCache(MethodHandle handle) {
        this.handle = handle;
      }

      @Override
      MethodHandle getHandle(boolean linked) {
        return handle;
      }

      @Override
      HandleCache updateCache(boolean linked, MethodHandleResult result) {
        checkArgument(
            result.cachability == MethodHandleResult.Cachability.ALWAYS,
            "Once a cache has transitioned to ALWAYS racy updatee shouldn't have a different"
                + " setting, got %s",
            result.cachability);
        // Ignore the result since we are always cachable and already cached.
        return this;
      }
    }
  }
}
