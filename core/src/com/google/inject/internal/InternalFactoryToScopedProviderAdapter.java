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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.inject.internal.InternalMethodHandles.findVirtualOrDie;
import static java.lang.invoke.MethodType.methodType;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.ListMultimap;
import com.google.errorprone.annotations.Keep;
import com.google.errorprone.annotations.concurrent.LazyInit;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.ProvisionException;
import com.google.inject.Scopes;
import com.google.inject.internal.ProviderToInternalFactoryAdapter.KeyedProviderToInternalFactoryAdapter;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Message;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import javax.annotation.Nullable;

/**
 * A factory that wraps a provider that has been scoped.
 *
 * @author crazybob@google.com (Bob Lee)
 */
class InternalFactoryToScopedProviderAdapter<T> extends InternalFactory<T> {
  /** Creates a factory around a {@link SingletonScope}-scoped provider. */
  static <T> InternalFactoryToScopedProviderAdapter<T> createForSingleton(
      Provider<? extends T> provider, Object source) {
    return new ForSingletonScope<>(provider, source);
  }

  /** Creates a factory around a non-singleton custom-scoped provider. */
  static <T> InternalFactoryToScopedProviderAdapter<T> createForCustomScope(
      Provider<? extends T> provider,
      ProviderToInternalFactoryAdapter<T> unscopedAdapter,
      Object source) {
    if (unscopedAdapter instanceof KeyedProviderToInternalFactoryAdapter) {
      return new ForCustomScope<>(
          provider, (KeyedProviderToInternalFactoryAdapter<T>) unscopedAdapter, source);
    } else {
      return new InternalFactoryToScopedProviderAdapter<>(provider, source);
    }
  }

  /**
   * Creates a fused {@link Scopes#SINGLETON} factory that collapses {@link
   * ProviderToInternalFactoryAdapter}, {@link SingletonScope}'s anonymous provider, its {@code
   * proxyCycleLock}, its eager {@link CycleDetectingLock}, and {@link ForSingletonScope} into a
   * single factory object once initialized.
   */
  static <T> InternalFactory<T> createFusedSingleton(
      Key<T> key, InjectorImpl injector, InternalFactory<? extends T> creator, Object source) {
    return new FusedSingletonFactory<>(key, injector, creator, source);
  }

  final Provider<? extends T> provider;
  final Object source;

  private InternalFactoryToScopedProviderAdapter(Provider<? extends T> provider, Object source) {
    this.provider = checkNotNull(provider, "provider");
    this.source = checkNotNull(source, "source");
  }

  /**
   * Returns the unscoped adapter that owns the dependency set on {@link InternalContext} by this
   * factory, or {@code null} for singleton/method-handle adapters.
   */
  @Nullable
  Object getDependencyOwner() {
    return null;
  }

  @Override
  public T get(InternalContext context, Dependency<?> dependency, boolean linked)
      throws InternalProvisionException {
    // Set the dependency here so it is available to scope implementations (such as SingletonScope)
    // The reason we need this is so that Scope implementations (and scope delegate providers) can
    // create proxies of super-interfaces to support cyclic dependencies.  It would be nice to
    // drop the setDependency method (and field), but that could only happen if cyclic proxies
    // were also dropped.
    Dependency<?> prevDep = context.getDependency();
    Object prevOwner = context.getDependencyOwner();
    context.setDependency(dependency, getDependencyOwner());
    try {
      T t = provider.get();
      if (t == null && !dependency.isNullable()) {
        InternalProvisionException.onNullInjectedIntoNonNullableDependency(source, dependency);
      }
      return t;
    } catch (RuntimeException userException) {
      throw InternalProvisionException.errorInProvider(userException).addSource(source);
    } finally {
      context.setDependency(prevDep, prevOwner);
    }
  }

  @Override
  MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
    // Call Provider.get() on the constant provider
    // ()->Object
    var invokeProvider =
        InternalMethodHandles.getProvider(
            MethodHandles.constant(jakarta.inject.Provider.class, provider));

    // Satisfy the signature for the factory protocol.
    // (InternalContext, Dependency) -> Object
    invokeProvider =
        MethodHandles.dropArguments(invokeProvider, 0, InternalContext.class, Dependency.class);
    // null check the result using the dependency.
    // ()->Object
    invokeProvider = InternalMethodHandles.nullCheckResult(invokeProvider, source);
    // Catch any RuntimeException as an InternalProvisionException.
    // ()->Object
    invokeProvider =
        InternalMethodHandles.catchRuntimeExceptionInProviderAndRethrowWithSource(
            invokeProvider, source);

    // We need to call 'setDependency' so it is available to scope implementations and scope
    // delegate providers. See comment in `get` method for more details.
    invokeProvider =
        MethodHandles.foldArguments(invokeProvider, INTERNAL_CONTEXT_SET_DEPENDENCY_HANDLE);
    return makeCachable(invokeProvider);
  }

  private static final MethodHandle INTERNAL_CONTEXT_SET_DEPENDENCY_HANDLE =
      InternalMethodHandles.findVirtualOrDie(
          InternalContext.class, "setDependency", methodType(void.class, Dependency.class));

  @Override
  public String toString() {
    return provider.toString();
  }

  /** Attaches reversed delegation-chain hop sources to {@code ipe} during error unwinding. */
  private static InternalProvisionException addHopSources(
      InternalProvisionException ipe, @Nullable Object[] hopSources) {
    if (hopSources != null) {
      for (int i = 0; i < hopSources.length; i++) {
        ipe = ipe.addSource(hopSources[i]);
      }
    }
    return ipe;
  }

  private static ProvisionException rethrowProviderError(
      RuntimeException userException,
      Object source,
      @Nullable Object[] hopSources,
      @Nullable Dependency<?> intermediateDependency,
      Object keyOrDependency) {
    InternalProvisionException ipe =
        addHopSources(
            InternalProvisionException.errorInProvider(userException).addSource(source),
            hopSources);
    if (intermediateDependency != null) {
      ipe = ipe.addSource(intermediateDependency);
    }
    return ipe.addSource(InternalFactory.toDependency(keyOrDependency)).toProvisionException();
  }

  /**
   * Non-singleton custom-scope adapter (used when method handles are disabled). Keeps zero extra
   * fields on {@link ForSingletonScope} while enabling zero-context direct {@link Provider} fast
   * paths for custom scopes such as {@code @RequestScoped}.
   */
  static final class ForCustomScope<T> extends InternalFactoryToScopedProviderAdapter<T> {
    private final KeyedProviderToInternalFactoryAdapter<T> unscopedAdapter;

    ForCustomScope(
        Provider<? extends T> provider,
        KeyedProviderToInternalFactoryAdapter<T> unscopedAdapter,
        Object source) {
      super(provider, source);
      this.unscopedAdapter = checkNotNull(unscopedAdapter, "unscopedAdapter");
    }

    @Override
    Object getDependencyOwner() {
      return unscopedAdapter;
    }

    /**
     * Returns whether a zero-context direct provider is safe for {@code lookupKey} on {@code
     * lookupInjector}: both injectors must agree on {@code disableCircularProxies} (so cache misses
     * entering the adapter's owning injector observe the same proxy policy), and either {@code
     * lookupKey} matches the scoped key or circular proxies are disabled (otherwise a miss needs
     * the super-interface {@link Dependency} on {@link InternalContext} to generate a proxy).
     */
    boolean canUseDirectProvider(InjectorImpl lookupInjector, Key<?> lookupKey) {
      boolean lookupDisableProxies = lookupInjector.options.disableCircularProxies;
      return lookupDisableProxies == unscopedAdapter.getInjector().options.disableCircularProxies
          && (lookupKey.equals(unscopedAdapter.getKey()) || lookupDisableProxies);
    }

    @Override
    public Provider<T> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
      if (dependency.getInjectionPoint() == null
          && dependency.isNullable()
          && canUseDirectProvider(injector, dependency.getKey())) {
        return makeScopedDirectProvider(dependency, /* hopSources= */ null, this);
      } else {
        return super.makeProvider(injector, dependency);
      }
    }

    @Override
    Provider<T> makeProviderForKey(InjectorImpl injector, Key<?> key) {
      if (canUseDirectProvider(injector, key)) {
        return makeScopedDirectProvider(key, /* hopSources= */ null, this);
      } else {
        return super.makeProviderForKey(injector, key);
      }
    }

    /**
     * Returns a zero-context direct {@link Provider} that invokes the scoped provider without
     * entering {@link InternalContext} on scope cache hits. Callers must ensure {@code
     * keyOrDependency} is nullable (either a freestanding {@link Key} or a nullable {@link
     * Dependency}). On a cache miss, {@link KeyedProviderToInternalFactoryAdapter#get()} enters
     * {@link InternalContext} lazily and falls back to {@code Dependency.get(key)}.
     */
    Provider<T> makeScopedDirectProvider(
        Object keyOrDependency, @Nullable Object[] hopSources, InternalFactory<?> toStringFactory) {
      return new ScopedDirectProvider<>(
          provider, source, keyOrDependency, hopSources, toStringFactory);
    }

    /**
     * Returns a zero-context direct {@link Provider} for {@code OptionalBinder} bindings backed by
     * this custom scope, wrapping the scoped result into a Java or Guava {@code Optional}.
     */
    <O> Provider<O> makeScopedOptionalDirectProvider(
        Object keyOrDependency,
        Dependency<?> targetDependency,
        @Nullable Object[] hopSources,
        InternalFactory<?> toStringFactory,
        boolean javaOptional) {
      return new ScopedOptionalDirectProvider<>(
          provider,
          source,
          keyOrDependency,
          targetDependency,
          hopSources,
          toStringFactory,
          javaOptional);
    }
  }

  /** Shared base for zero-context direct custom-scope providers. */
  private abstract static class AbstractScopedDirectProvider<T, R> implements Provider<R> {
    final Provider<? extends T> provider;
    final Object source;
    final Object keyOrDependency;
    @Nullable final Object[] hopSources;
    private final InternalFactory<?> toStringFactory;

    AbstractScopedDirectProvider(
        Provider<? extends T> provider,
        Object source,
        Object keyOrDependency,
        @Nullable Object[] hopSources,
        InternalFactory<?> toStringFactory) {
      this.provider = provider;
      this.source = source;
      this.keyOrDependency = keyOrDependency;
      this.hopSources = hopSources;
      this.toStringFactory = toStringFactory;
    }

    @Override
    public final String toString() {
      return toStringFactory.toString();
    }
  }

  /**
   * Zero-context direct provider for nullable freestanding lookups backed by a custom scope. Keeps
   * the hot {@link #get()} path to a single {@code provider.get()} call while attaching source and
   * delegation hop sources only if a {@link RuntimeException} is thrown.
   */
  private static final class ScopedDirectProvider<T> extends AbstractScopedDirectProvider<T, T> {
    ScopedDirectProvider(
        Provider<? extends T> provider,
        Object source,
        Object keyOrDependency,
        @Nullable Object[] hopSources,
        InternalFactory<?> toStringFactory) {
      super(provider, source, keyOrDependency, hopSources, toStringFactory);
    }

    @Override
    public T get() {
      try {
        return provider.get();
      } catch (RuntimeException userException) {
        throw rethrowProviderError(
            userException, source, hopSources, /* intermediateDependency= */ null, keyOrDependency);
      }
    }
  }

  private static final class ScopedOptionalDirectProvider<T, O>
      extends AbstractScopedDirectProvider<T, O> {
    private final Dependency<?> targetDependency;
    private final boolean javaOptional;

    ScopedOptionalDirectProvider(
        Provider<? extends T> provider,
        Object source,
        Object keyOrDependency,
        Dependency<?> targetDependency,
        @Nullable Object[] hopSources,
        InternalFactory<?> toStringFactory,
        boolean javaOptional) {
      super(provider, source, keyOrDependency, hopSources, toStringFactory);
      this.targetDependency = targetDependency;
      this.javaOptional = javaOptional;
    }

    @Override
    @SuppressWarnings(
        "unchecked") // caller expects Optional<T> or Guava Optional<T> matching javaOptional
    public O get() {
      try {
        T value = provider.get();
        return (O)
            (javaOptional
                ? java.util.Optional.ofNullable(value)
                : com.google.common.base.Optional.fromNullable(value));
      } catch (RuntimeException userException) {
        throw rethrowProviderError(
            userException, source, hopSources, targetDependency, keyOrDependency);
      }
    }
  }

  /**
   * A factory that wraps a provider that has been scoped by the singleton scope.
   *
   * <p>This special case allows us to optimize the behavior of Provider instances for singleton
   * bindings. See https://github.com/google/guice/issues/1802 for more details.
   */
  static final class ForSingletonScope<T> extends InternalFactoryToScopedProviderAdapter<T>
      implements InternalFactory.CachedSingletonFactory {
    private static final Object UNINITIALIZED_VALUE = new Object();

    // Cache the values here so we can optimize the behavior of Provider instances.
    // We do not use a lock but rather a volatile field to safely publish values.  This means we
    // might compute the value multiple times, but we rely on internal synchronization inside the
    // singleton scope to ensure that we only compute the value once.
    // See https://github.com/google/guice/issues/1802 for more details.
    @LazyInit private volatile Object value = UNINITIALIZED_VALUE;

    ForSingletonScope(Provider<? extends T> provider, Object source) {
      super(provider, source);
    }

    /**
     * Returns the cached non-null singleton instance if already initialized, or {@code null} if
     * uninitialized or initialized to {@code null}.
     */
    @Override
    @Nullable
    public Object peekCachedNonNullValue() {
      Object v = this.value;
      return v != UNINITIALIZED_VALUE ? v : null;
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return true;
    }

    @Nullable
    @Override
    @SuppressWarnings("unchecked") // Cached non-null value was produced by this T factory.
    T peekCachedInvariantValue() {
      return (T) peekCachedNonNullValue();
    }

    @Override
    public T get(InternalContext context, Dependency<?> dependency, boolean linked)
        throws InternalProvisionException {
      Object value = this.value;
      if (value != UNINITIALIZED_VALUE) {
        // safe because we only store values of T or UNINITIALIZED_VALUE
        @SuppressWarnings("unchecked")
        T typedValue = (T) value;
        if (typedValue == null && !dependency.isNullable()) {
          InternalProvisionException.onNullInjectedIntoNonNullableDependency(source, dependency);
        }
        return typedValue;
      }
      T t = super.get(context, dependency, linked);
      if (!context.areCircularProxiesEnabled() || !BytecodeGen.isCircularProxy(t)) {
        // Avoid caching circular proxies.
        this.value = t;
      }
      return t;
    }

    @Override
    MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
      // If it is somehow already initialized, we can return a constant handle.
      Object value = this.value;
      if (value != UNINITIALIZED_VALUE) {
        return makeCachable(getHandleForConstant(source, value));
      }
      // Otherwise we bind to a callsite that will patch itself once it is initialized.
      var result = super.makeHandle(context, linked);
      checkState(result.cachability == MethodHandleResult.Cachability.ALWAYS);
      return makeCachable(new SingletonCallSite(result.methodHandle, source).dynamicInvoker());
    }

    private static MethodHandle getHandleForConstant(Object source, Object value) {
      var handle = InternalMethodHandles.constantFactoryGetHandle(value);
      // Since this is a constant, we only need to null check if it is actually null.
      if (value == null) {
        handle = InternalMethodHandles.nullCheckResult(handle, source);
      }
      return handle;
    }

    /**
     * A special callsite that allows us to take advantage of the singleton scope semantics.
     *
     * <p>After initialization we can patch the callsite with a constant, which should unlock some
     * inlining opportunities.
     */
    static final class SingletonCallSite extends MutableCallSite {
      static final MethodHandle BOOTSTRAP_CALL_MH =
          findVirtualOrDie(
              SingletonCallSite.class,
              "boostrapCallSite",
              methodType(Object.class, Object.class, InternalContext.class, Dependency.class));

      private final Object source;

      SingletonCallSite(MethodHandle actualGetHandle, Object source) {
        super(actualGetHandle.type());
        this.source = source;
        // Invoke the 'actual' handle and then pass the result to the `boostrapCallSite` method.
        // This will allow us to eventually 'fold' the result into the callsite.
        // (InternalContext, InternalContext) -> Object
        var invokeBootstrap =
            MethodHandles.foldArguments(BOOTSTRAP_CALL_MH.bindTo(this), actualGetHandle);
        setTarget(invokeBootstrap);
      }

      @Keep
      Object boostrapCallSite(Object result, InternalContext context, Dependency<?> dependency) {
        // Don't cache circular, proxies.
        if (!context.areCircularProxiesEnabled() || !BytecodeGen.isCircularProxy(result)) {
          setTarget(getHandleForConstant(source, result));
          // This ensures that other threads will see the new target.  This isn't strictly necessary
          // since the underlying provider is both ThreadSafe and idempotent, but it should improve
          // performance by giving the JIT and easy optimization opportunity.
          MutableCallSite.syncAll(new MutableCallSite[] {this});
        }
        // otherwise we shouldn't cache the result.
        return result;
      }
    }

    private T getAndCache(InjectorImpl injector, Dependency<?> dependency)
        throws InternalProvisionException {
      try (InternalContext context = injector.enterContext()) {
        return get(context, dependency, /* linked= */ false);
      }
    }

    @Override
    @Nullable
    Object getConstantValueIfAvailable(int remainingHops) {
      Object v = this.value;
      if (v == UNINITIALIZED_VALUE) {
        return null;
      } else {
        return v != null ? v : NOT_CONSTANT;
      }
    }

    @Override
    Provider<T> makeProviderForKey(InjectorImpl injector, Key<?> key) {
      var value = this.value;
      if (value != UNINITIALIZED_VALUE) {
        if (value == null) {
          return new InstanceProvider<>(null, this);
        } else {
          // safe because we only store values of T or UNINITIALIZED_VALUE
          @SuppressWarnings("unchecked")
          T typedValue = (T) value;
          return InternalFactory.makeProviderFor(typedValue, this);
        }
      } else {
        return makeNullableProvider(injector, key);
      }
    }

    @Override
    public Provider<T> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
      var value = this.value;
      if (value != UNINITIALIZED_VALUE) {
        // safe because we only store values of T or UNINITIALIZED_VALUE
        @SuppressWarnings("unchecked")
        T typedValue = (T) value;
        return InternalFactory.makeProviderForNullable(typedValue, this, dependency, source);
      } else if (dependency.isNullable()) {
        return makeNullableProvider(injector, dependency);
      } else {
        return new Provider<T>() {
          @Override
          public T get() {
            try {
              Object value = ForSingletonScope.this.value;
              if (value != UNINITIALIZED_VALUE) {
                if (value == null) {
                  InternalProvisionException.onNullInjectedIntoNonNullableDependency(
                      source, dependency);
                }
                // safe because we only store values of T or UNINITIALIZED_VALUE
                @SuppressWarnings("unchecked")
                T typedValue = (T) value;
                return typedValue;
              }
              return getAndCache(injector, dependency);
            } catch (InternalProvisionException e) {
              throw e.addSource(dependency).toProvisionException();
            }
          }

          @Override
          public String toString() {
            return ForSingletonScope.this.toString();
          }
        };
      }
    }

    private Provider<T> makeNullableProvider(InjectorImpl injector, Object keyOrDependency) {
      return new NullableSingletonProvider(injector, keyOrDependency);
    }

    /** Lazy nullable singleton provider that materializes {@link Dependency} only on init miss. */
    final class NullableSingletonProvider
        implements Provider<T>, InternalFactory.CachedSingletonProvider {
      private final InjectorImpl injector;
      private final Object keyOrDependency;

      NullableSingletonProvider(InjectorImpl injector, Object keyOrDependency) {
        this.injector = injector;
        this.keyOrDependency = keyOrDependency;
      }

      @Override
      @Nullable
      public Object peekCachedNonNullValue() {
        return ForSingletonScope.this.peekCachedNonNullValue();
      }

      @Override
      public T get() {
        Object value = ForSingletonScope.this.value;
        if (value != UNINITIALIZED_VALUE) {
          // safe because we only store values of T or UNINITIALIZED_VALUE
          @SuppressWarnings("unchecked")
          T typedValue = (T) value;
          return typedValue;
        }
        Dependency<?> dependency = InternalFactory.toDependency(keyOrDependency);
        try {
          return getAndCache(injector, dependency);
        } catch (InternalProvisionException e) {
          throw e.addSource(dependency).toProvisionException();
        }
      }

      @Override
      public String toString() {
        return ForSingletonScope.this.toString();
      }
    }
  }

  /**
   * Temporary initialization state held by {@link FusedSingletonFactory} until a non-proxy
   * singleton value is published, after which it is replaced by {@link #creator} so all locking and
   * proxy metadata become eligible for GC.
   */
  private static final class SingletonInitState<T> {
    final Key<T> key;
    final InjectorImpl injector;
    final InternalFactory<? extends T> creator;
    @Nullable volatile CycleDetectingLock<Key<?>> creationLock;
    @Nullable DelegatingInvocationHandler invocationHandler;

    SingletonInitState(Key<T> key, InjectorImpl injector, InternalFactory<? extends T> creator) {
      this.key = key;
      this.injector = injector;
      this.creator = creator;
    }

    CycleDetectingLock<Key<?>> getOrCreateLock() {
      CycleDetectingLock<Key<?>> lock = creationLock;
      if (lock == null) {
        synchronized (this) {
          lock = creationLock;
          if (lock == null) {
            lock = SingletonScope.createLock(key);
            creationLock = lock;
          }
        }
      }
      return lock;
    }
  }

  /**
   * Fused {@link Scopes#SINGLETON} factory used when MethodHandles are disabled. Once initialized,
   * retains only {@code source}, {@code value}, and {@code creator} (preserving exact {@code
   * creator[Scopes.SINGLETON]} {@link #toString()} parity) and also acts directly as the
   * freestanding nullable {@link Provider} before initialization.
   */
  static final class FusedSingletonFactory<T> extends InternalFactory<T>
      implements Provider<T>,
          InternalFactory.CachedSingletonFactory,
          InternalFactory.CachedSingletonProvider {
    private static final Object UNINITIALIZED_VALUE = new Object();

    private final Object source;
    @LazyInit private volatile Object value = UNINITIALIZED_VALUE;
    // Holds SingletonInitState<T> until a non-proxy value is published, then switches to `creator`.
    private volatile Object stateOrCreator;

    FusedSingletonFactory(
        Key<T> key, InjectorImpl injector, InternalFactory<? extends T> creator, Object source) {
      this.source = checkNotNull(source, "source");
      this.stateOrCreator =
          new SingletonInitState<>(
              checkNotNull(key, "key"),
              checkNotNull(injector, "injector"),
              checkNotNull(creator, "creator"));
    }

    @Override
    @Nullable
    public Object peekCachedNonNullValue() {
      Object v = this.value;
      return v != UNINITIALIZED_VALUE ? v : null;
    }

    @Override
    @Nullable
    Object getConstantValueIfAvailable(int remainingHops) {
      Object v = this.value;
      if (v == UNINITIALIZED_VALUE) {
        return null;
      } else {
        return v != null ? v : NOT_CONSTANT;
      }
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return true;
    }

    @Nullable
    @Override
    @SuppressWarnings("unchecked") // Cached non-null value was produced by this T factory.
    T peekCachedInvariantValue() {
      return (T) peekCachedNonNullValue();
    }

    private T checkNullability(Object initializedValue, Dependency<?> dependency)
        throws InternalProvisionException {
      @SuppressWarnings("unchecked") // value holds only T or UNINITIALIZED_VALUE
      T typedValue = (T) initializedValue;
      if (typedValue == null && !dependency.isNullable()) {
        InternalProvisionException.onNullInjectedIntoNonNullableDependency(source, dependency);
      }
      return typedValue;
    }

    @Override
    public T get(InternalContext context, Dependency<?> dependency, boolean linked)
        throws InternalProvisionException {
      Object val = this.value;
      if (val != UNINITIALIZED_VALUE) {
        return checkNullability(val, dependency);
      } else {
        return getSlow(context, dependency);
      }
    }

    @Override
    public T get() {
      Object val = this.value;
      if (val != UNINITIALIZED_VALUE) {
        @SuppressWarnings("unchecked") // value holds only T or UNINITIALIZED_VALUE
        T typedValue = (T) val;
        return typedValue;
      } else {
        Object sc = this.stateOrCreator;
        if (!(sc instanceof SingletonInitState)) {
          @SuppressWarnings("unchecked") // value holds only T or UNINITIALIZED_VALUE
          T typedValue = (T) this.value;
          return typedValue;
        } else {
          SingletonInitState<?> state = (SingletonInitState<?>) sc;
          Dependency<?> dep = Dependency.get(state.key);
          try (InternalContext context = state.injector.enterContext()) {
            return get(context, dep, /* linked= */ false);
          } catch (InternalProvisionException e) {
            throw e.addSource(dep).toProvisionException();
          }
        }
      }
    }

    private T getSlow(InternalContext context, Dependency<?> dependency)
        throws InternalProvisionException {
      Object sc = this.stateOrCreator;
      if (!(sc instanceof SingletonInitState)) {
        // Safe because `value` is published strictly before replacing `stateOrCreator`.
        return checkNullability(this.value, dependency);
      }

      @SuppressWarnings("unchecked") // stateOrCreator holds SingletonInitState<T> before publish
      SingletonInitState<T> state = (SingletonInitState<T>) sc;
      CycleDetectingLock<Key<?>> creationLock = state.getOrCreateLock();
      ListMultimap<Thread, Key<?>> locksCycle = creationLock.lockOrDetectPotentialLocksCycle();

      if (locksCycle.isEmpty()) {
        try {
          if (this.value == UNINITIALIZED_VALUE) {
            T provided;
            Dependency<?> prevDep = context.getDependency();
            Object prevOwner = context.getDependencyOwner();
            if (prevDep != null || prevOwner != null) {
              context.setDependency(null, null);
            }
            try {
              provided = state.creator.getSingleUse(context, dependency, /* linked= */ true);
            } catch (InternalProvisionException ipe) {
              throw ipe.addSource(source);
            } catch (RuntimeException userException) {
              throw InternalProvisionException.errorInProvider(userException).addSource(source);
            } finally {
              if (prevDep != null || prevOwner != null) {
                context.setDependency(prevDep, prevOwner);
              }
            }

            if (this.value == UNINITIALIZED_VALUE) {
              if (Scopes.isCircularProxy(provided)) {
                return provided;
              }
              synchronized (state) {
                if (state.invocationHandler != null) {
                  state.invocationHandler.setDelegate(provided);
                  state.invocationHandler = null;
                }
                // Publish `value` strictly before replacing `stateOrCreator = state.creator` so
                // concurrent readers seeing !(stateOrCreator instanceof SingletonInitState)
                // always observe the initialized value.
                this.value = provided;
                this.stateOrCreator = state.creator;
              }
            } else {
              @SuppressWarnings("ReferenceEquality") // exact identity check matching SingletonScope
              boolean sameInstance = this.value == provided;
              if (!sameInstance) {
                throw InternalProvisionException.errorInProvider(
                        new IllegalStateException(
                            "Singleton is called recursively returning different results"))
                    .addSource(source);
              }
            }
          }
        } finally {
          creationLock.unlock();
        }
      } else {
        T proxy = createCircularProxyOrThrow(context, state, dependency, locksCycle);
        if (proxy != null) {
          return proxy;
        }
      }

      Object initialized = this.value;
      checkState(
          initialized != UNINITIALIZED_VALUE,
          "Internal error: Singleton is not initialized contrary to our expectations");
      return checkNullability(initialized, dependency);
    }

    /**
     * Resolves a cross-thread singleton lock cycle by creating a circular proxy under {@code
     * state}'s monitor or throwing a cycle error, returning {@code null} if {@link #value} became
     * initialized before the monitor was acquired.
     */
    @Nullable
    private T createCircularProxyOrThrow(
        InternalContext context,
        SingletonInitState<T> state,
        @Nullable Dependency<?> dependency,
        ListMultimap<Thread, Key<?>> locksCycle)
        throws InternalProvisionException {
      synchronized (state) {
        if (this.value != UNINITIALIZED_VALUE) {
          return null;
        }
        Class<?> rawType =
            dependency != null
                ? dependency.getKey().getTypeLiteral().getRawType()
                : state.key.getTypeLiteral().getRawType();
        try {
          if (!context.areCircularProxiesEnabled()) {
            throw InternalProvisionException.circularDependenciesDisabled(rawType);
          } else if (!rawType.isInterface()) {
            throw InternalProvisionException.cannotProxyClass(rawType);
          }
          if (state.invocationHandler == null) {
            state.invocationHandler = new DelegatingInvocationHandler();
          }
          @SuppressWarnings("unchecked") // rawType is assignable to T (verified by Guice binding)
          T proxy = (T) BytecodeGen.newCircularProxy(rawType, state.invocationHandler);
          return proxy;
        } catch (InternalProvisionException e) {
          Message proxyCreationError = Iterables.getOnlyElement(e.getErrors());
          Message cycleDependenciesMessage =
              SingletonScope.createCycleDependenciesMessage(locksCycle, proxyCreationError);
          throw InternalProvisionException.errorInProvider(
                  new ProvisionException(
                      ImmutableList.of(cycleDependenciesMessage, proxyCreationError)))
              .addSource(source);
        }
      }
    }

    private T getAndCache(InjectorImpl injector, Dependency<?> dependency)
        throws InternalProvisionException {
      try (InternalContext context = injector.enterContext()) {
        return get(context, dependency, /* linked= */ false);
      }
    }

    @Override
    Provider<T> makeProviderForKey(InjectorImpl injector, Key<?> key) {
      Object val = this.value;
      if (val != UNINITIALIZED_VALUE) {
        @SuppressWarnings("unchecked") // value holds only T or UNINITIALIZED_VALUE
        T typedValue = (T) val;
        return new InstanceProvider<>(typedValue, this);
      } else {
        return makeNullableProvider(injector, key);
      }
    }

    @Override
    public Provider<T> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
      Object val = this.value;
      if (val != UNINITIALIZED_VALUE) {
        @SuppressWarnings("unchecked") // value holds only T or UNINITIALIZED_VALUE
        T typedValue = (T) val;
        return InternalFactory.makeProviderForNullable(typedValue, this, dependency, source);
      } else if (dependency.isNullable()) {
        return makeNullableProvider(injector, dependency);
      } else {
        return new Provider<T>() {
          @Override
          public T get() {
            try {
              Object v = FusedSingletonFactory.this.value;
              if (v != UNINITIALIZED_VALUE) {
                return checkNullability(v, dependency);
              } else {
                return getAndCache(injector, dependency);
              }
            } catch (InternalProvisionException e) {
              throw e.addSource(dependency).toProvisionException();
            }
          }

          @Override
          public String toString() {
            return FusedSingletonFactory.this.toString();
          }
        };
      }
    }

    private Provider<T> makeNullableProvider(InjectorImpl injector, Object keyOrDependency) {
      Object sc = this.stateOrCreator;
      if (sc instanceof SingletonInitState) {
        SingletonInitState<?> state = (SingletonInitState<?>) sc;
        if (injector == state.injector) {
          if (keyOrDependency instanceof Key) {
            if (keyOrDependency.equals(state.key)) {
              return this;
            }
          } else if (keyOrDependency instanceof Dependency) {
            Dependency<?> dep = (Dependency<?>) keyOrDependency;
            if (dep.getInjectionPoint() == null && dep.getKey().equals(state.key)) {
              return this;
            }
          }
        }
      }
      return new FusedNullableSingletonProvider(injector, keyOrDependency);
    }

    /** Lazy nullable singleton provider that materializes {@link Dependency} only on init miss. */
    final class FusedNullableSingletonProvider
        implements Provider<T>, InternalFactory.CachedSingletonProvider {
      private final InjectorImpl injector;
      private final Object keyOrDependency;

      FusedNullableSingletonProvider(InjectorImpl injector, Object keyOrDependency) {
        this.injector = injector;
        this.keyOrDependency = keyOrDependency;
      }

      @Override
      @Nullable
      public Object peekCachedNonNullValue() {
        return FusedSingletonFactory.this.peekCachedNonNullValue();
      }

      @Override
      public T get() {
        Object v = FusedSingletonFactory.this.value;
        if (v != UNINITIALIZED_VALUE) {
          @SuppressWarnings("unchecked") // value holds only T or UNINITIALIZED_VALUE
          T typedValue = (T) v;
          return typedValue;
        } else {
          Dependency<?> dependency = InternalFactory.toDependency(keyOrDependency);
          try {
            return getAndCache(injector, dependency);
          } catch (InternalProvisionException e) {
            throw e.addSource(dependency).toProvisionException();
          }
        }
      }

      @Override
      public String toString() {
        return FusedSingletonFactory.this.toString();
      }
    }

    @Override
    MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
      throw new UnsupportedOperationException(
          "FusedSingletonFactory is only created when MethodHandles are disabled");
    }

    @Override
    public String toString() {
      Object sc = this.stateOrCreator;
      Object creator =
          (sc instanceof SingletonInitState) ? ((SingletonInitState<?>) sc).creator : sc;
      return String.format("%s[%s]", creator, Scopes.SINGLETON);
    }
  }
}
