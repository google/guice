/*
 * Copyright (C) 2016 Google Inc.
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
import static com.google.inject.internal.Errors.checkConfiguration;
import static com.google.inject.internal.InternalMethodHandles.castReturnToObject;
import static com.google.inject.util.Types.newParameterizedType;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.lang.invoke.MethodType.methodType;

import com.google.common.base.Optional;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.concurrent.LazyInit;
import com.google.inject.Binder;
import com.google.inject.Binding;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.Provider;
import com.google.inject.TypeLiteral;
import com.google.inject.binder.LinkedBindingBuilder;
import com.google.inject.internal.InternalProviderInstanceBindingImpl.InitializationTiming;
import com.google.inject.multibindings.MultibindingsTargetVisitor;
import com.google.inject.multibindings.OptionalBinderBinding;
import com.google.inject.spi.BindingTargetVisitor;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.ProviderInstanceBinding;
import com.google.inject.spi.ProviderWithExtensionVisitor;
import com.google.inject.util.Types;
import java.io.Serializable;
import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Type;
import java.util.NoSuchElementException;
import java.util.Set;
import javax.annotation.Nullable;
import jakarta.inject.Qualifier;

/**
 * The actual OptionalBinder plays several roles. It implements Module to hide that fact from the
 * public API, and installs the various bindings that are exposed to the user.
 */
public final class RealOptionalBinder<T> implements Module {
  public static <T> RealOptionalBinder<T> newRealOptionalBinder(Binder binder, Key<T> type) {
    binder = binder.skipSources(RealOptionalBinder.class);
    RealOptionalBinder<T> optionalBinder = new RealOptionalBinder<>(binder, type);
    binder.install(optionalBinder);
    return optionalBinder;
  }

  @SuppressWarnings("unchecked")
  static <T> TypeLiteral<Optional<T>> optionalOf(TypeLiteral<T> type) {
    return (TypeLiteral<Optional<T>>)
        TypeLiteral.get(Types.newParameterizedType(Optional.class, type.getType()));
  }

  @SuppressWarnings("unchecked")
  static <T> TypeLiteral<java.util.Optional<T>> javaOptionalOf(TypeLiteral<T> type) {
    return (TypeLiteral<java.util.Optional<T>>)
        TypeLiteral.get(Types.newParameterizedType(java.util.Optional.class, type.getType()));
  }

  @SuppressWarnings("unchecked")
  static <T> TypeLiteral<Optional<jakarta.inject.Provider<T>>> optionalOfJakartaProvider(
      TypeLiteral<T> type) {
    return (TypeLiteral<Optional<jakarta.inject.Provider<T>>>)
        TypeLiteral.get(
            Types.newParameterizedType(
                Optional.class,
                newParameterizedType(jakarta.inject.Provider.class, type.getType())));
  }

  @SuppressWarnings("unchecked")
  static <T>
      TypeLiteral<java.util.Optional<jakarta.inject.Provider<T>>> javaOptionalOfJakartaProvider(
          TypeLiteral<T> type) {
    return (TypeLiteral<java.util.Optional<jakarta.inject.Provider<T>>>)
        TypeLiteral.get(
            Types.newParameterizedType(
                java.util.Optional.class,
                newParameterizedType(jakarta.inject.Provider.class, type.getType())));
  }

  @SuppressWarnings("unchecked")
  static <T> TypeLiteral<Optional<Provider<T>>> optionalOfProvider(TypeLiteral<T> type) {
    return (TypeLiteral<Optional<Provider<T>>>)
        TypeLiteral.get(
            Types.newParameterizedType(
                Optional.class, newParameterizedType(Provider.class, type.getType())));
  }

  @SuppressWarnings("unchecked")
  static <T> TypeLiteral<java.util.Optional<Provider<T>>> javaOptionalOfProvider(
      TypeLiteral<T> type) {
    return (TypeLiteral<java.util.Optional<Provider<T>>>)
        TypeLiteral.get(
            Types.newParameterizedType(
                java.util.Optional.class, newParameterizedType(Provider.class, type.getType())));
  }

  @SuppressWarnings("unchecked")
  static <T> Key<Provider<T>> providerOf(Key<T> key) {
    Type providerT = Types.providerOf(key.getTypeLiteral().getType());
    return (Key<Provider<T>>) key.ofType(providerT);
  }

  enum Source {
    DEFAULT,
    ACTUAL
  }

  @Retention(RUNTIME)
  @Qualifier
  @interface Default {
    String value();
  }

  @Retention(RUNTIME)
  @Qualifier
  @interface Actual {
    String value();
  }

  private final BindingSelection<T> bindingSelection;
  private final Binder binder;

  private RealOptionalBinder(Binder binder, Key<T> typeKey) {
    this.bindingSelection = new BindingSelection<>(typeKey);
    this.binder = binder;
  }

  /**
   * Adds a binding for T. Multiple calls to this are safe, and will be collapsed as duplicate
   * bindings.
   */
  private void addDirectTypeBinding(Binder binder) {
    binder
        .bind(bindingSelection.getDirectKey())
        .toProvider(new RealDirectTypeProvider<T>(bindingSelection));
  }

  /**
   * Returns the key to use for the default binding.
   *
   * <p>As a side effect this installs support for the 'direct type', so a binding for {@code T}
   * will be made available.
   */
  Key<T> getKeyForDefaultBinding() {
    bindingSelection.checkNotInitialized();
    addDirectTypeBinding(binder);
    return bindingSelection.getKeyForDefaultBinding();
  }

  public LinkedBindingBuilder<T> setDefault() {
    return binder.bind(getKeyForDefaultBinding());
  }

  /**
   * Returns the key to use for the actual binding, overrides the default if set.
   *
   * <p>As a side effect this installs support for the 'direct type', so a binding for {@code T}
   * will be made available.
   */
  Key<T> getKeyForActualBinding() {
    bindingSelection.checkNotInitialized();
    addDirectTypeBinding(binder);
    return bindingSelection.getKeyForActualBinding();
  }

  public LinkedBindingBuilder<T> setBinding() {
    return binder.bind(getKeyForActualBinding());
  }

  @SuppressWarnings({"unchecked", "rawtypes"}) // we use raw Key to link bindings together.
  @Override
  public void configure(Binder binder) {
    bindingSelection.checkNotInitialized();
    Key<T> key = bindingSelection.getDirectKey();
    TypeLiteral<T> typeLiteral = key.getTypeLiteral();
    // Every OptionalBinder gets the following types bound
    // * {cgcb,ju}.Optional<Provider<T>>
    // * {cgcb,ju}.Optional<jakarta.inject.Provider<T>>
    // * {cgcb,ju}.Optional<T>
    // If setDefault() or setBinding() is called then also
    // * T is bound

    // cgcb.Optional<c.g.i.Provider<T>>
    Key<Optional<Provider<T>>> guavaOptProviderKey = key.ofType(optionalOfProvider(typeLiteral));
    binder
        .bind(guavaOptProviderKey)
        .toProvider(new RealOptionalProviderProvider<>(bindingSelection));
    // ju.Optional<c.g.i.Provider<T>>
    Key<java.util.Optional<Provider<T>>> javaOptProviderKey =
        key.ofType(javaOptionalOfProvider(typeLiteral));
    binder
        .bind(javaOptProviderKey)
        .toProvider(new JavaOptionalProviderProvider<>(bindingSelection));

    // Provider is assignable to jakarta.inject.Provider and the provider that the factory contains
    // cannot be modified so we can use some rawtypes hackery to share the same implementation.
    // cgcb.Optional<jakarta.inject.Provider<T>>
    binder.bind(key.ofType(optionalOfJakartaProvider(typeLiteral))).to((Key) guavaOptProviderKey);
    // ju.Optional<jakarta.inject.Provider<T>>
    binder
        .bind(key.ofType(javaOptionalOfJakartaProvider(typeLiteral)))
        .to((Key) javaOptProviderKey);

    // cgcb.Optional<T>
    Key<Optional<T>> guavaOptKey = key.ofType(optionalOf(typeLiteral));
    binder
        .bind(guavaOptKey)
        .toProvider(new RealOptionalKeyProvider<>(bindingSelection, guavaOptKey));
    // ju.Optional<T>
    Key<java.util.Optional<T>> javaOptKey = key.ofType(javaOptionalOf(typeLiteral));
    binder.bind(javaOptKey).toProvider(new JavaOptionalProvider<>(bindingSelection, javaOptKey));
  }

  /**
   * Shared base for {@link JavaOptionalProvider} and {@link RealOptionalKeyProvider}, providing
   * lazy invariant caching when the target factory is invariant (constant, {@code @Singleton}, or
   * invariant collection) and provisions cleanly without circular proxies.
   */
  private abstract static class CachingOptionalProvider<T, O>
      extends RealOptionalBinderProviderWithDependencies<T, O>
      implements ProviderWithExtensionVisitor<O>, OptionalBinderBinding<O> {
    private final Key<O> optionalKey;

    // Assigned to non-null values during initialization iff a target binding exists.
    private Dependency<?> targetDependency;
    private InternalFactory<? extends T> target;

    /**
     * Lazily cached {@code Optional} wrapper when {@link #target} is invariant and provisions
     * cleanly without circular proxies, or {@link InternalFactory#NOT_CACHEABLE} when
     * non-invariant.
     */
    @LazyInit private volatile Object cachedOptional;

    CachingOptionalProvider(BindingSelection<T> bindingSelection, Key<O> optionalKey) {
      super(bindingSelection);
      this.optionalKey = optionalKey;
    }

    abstract O emptyOptional();

    abstract O ofNullable(@Nullable T value);

    abstract MethodHandle ofNullableHandle();

    abstract boolean isJavaOptional();

    @SuppressWarnings("ReferenceEquality") // Sentinel identity check against NOT_CACHEABLE.
    private boolean isCacheable(int remainingHops) {
      if (!isInitialized()) {
        return false;
      }
      InternalFactory<? extends T> local = target;
      if (local == null) {
        return true;
      }
      Object cached = cachedOptional;
      if (cached == InternalFactory.NOT_CACHEABLE) {
        return false;
      } else if (cached != null) {
        return true;
      } else if (remainingHops <= 0) {
        return false;
      } else if (InternalFactory.isInvariantFactory(local, remainingHops - 1)) {
        return true;
      } else {
        if (remainingHops == InternalFactory.MAX_INVARIANT_DEPTH) {
          cachedOptional = InternalFactory.NOT_CACHEABLE;
        }
        return false;
      }
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return provisionCallback == null && isCacheable(remainingHops);
    }

    @Nullable
    @Override
    @SuppressWarnings({
      "ReferenceEquality", // Sentinel identity check against NOT_CACHEABLE.
      "unchecked", // Non-sentinel cachedOptional always holds an Optional of type O.
    })
    O peekCachedInvariantValue() {
      if (!isInitialized() || provisionCallback != null) {
        return null;
      } else if (target == null) {
        return emptyOptional();
      } else {
        Object cached = cachedOptional;
        return (cached != null && cached != InternalFactory.NOT_CACHEABLE) ? (O) cached : null;
      }
    }

    @Override
    void doInitialize() {
      if (bindingSelection.getBinding() != null) {
        target = bindingSelection.getBinding().getInternalFactory();
        targetDependency = bindingSelection.getDependency();
      }
    }

    @Override
    @SuppressWarnings("ReferenceEquality") // Sentinel identity check against NOT_CACHEABLE.
    protected O doProvision(InternalContext context, Dependency<?> currentDependency)
        throws InternalProvisionException {
      InternalFactory<? extends T> local = target;
      if (local == null) {
        return emptyOptional();
      }
      Object cached = cachedOptional;
      if (cached != null && cached != InternalFactory.NOT_CACHEABLE) {
        @SuppressWarnings("unchecked") // Non-sentinel cachedOptional always holds type O.
        O cachedResult = (O) cached;
        return cachedResult;
      }
      boolean canCache = cached == null && isCacheable(InternalFactory.MAX_INVARIANT_DEPTH);
      Dependency<?> localDependency = targetDependency;
      T result;
      try {
        // currentDependency is Optional<? super T>, so we really just need to set the target
        // dependency to ? super T, but we are currently setting it to T. We could hypothetically
        // make it easier for our delegate to generate proxies by modifying the dependency, but that
        // would also require us to rewrite the key on each call. So for now we don't do it.
        result = local.get(context, localDependency, false);
      } catch (InternalProvisionException ipe) {
        throw ipe.addSource(localDependency);
      }
      O wrapped = ofNullable(result);
      if (canCache && InternalFactory.isPublishedInvariantValue(local, result)) {
        // Safe publication: Optional is immutable and published via volatile write.
        cachedOptional = wrapped;
      }
      return wrapped;
    }

    @Override
    protected Provider<O> doMakeProvider(InjectorImpl injector, Object keyOrDependency) {
      if (target == null) {
        return InternalFactory.makeProviderFor(emptyOptional(), this);
      } else if (provisionCallback != null) {
        return InternalFactory.makeDefaultProvider(this, injector, keyOrDependency);
      } else {
        return InternalFactory.makeDelegatingOptionalProvider(
            this, target, injector, keyOrDependency, targetDependency, isJavaOptional());
      }
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      if (target == null) {
        return InternalMethodHandles.constantFactoryGetHandle(emptyOptional());
      }
      var handle =
          MethodHandles.insertArguments(
              target.getHandle(context, /* linked= */ false), 1, targetDependency);
      handle =
          InternalMethodHandles.catchInternalProvisionExceptionAndRethrowWithSource(
              handle, targetDependency);
      return MethodHandles.dropArguments(
          castReturnToObject(MethodHandles.filterReturnValue(handle, ofNullableHandle())),
          1,
          Dependency.class);
    }

    @Override
    public ImmutableSet<Dependency<?>> getDependencies() {
      return bindingSelection.dependencies();
    }

    @SuppressWarnings("unchecked") // MultibindingsTargetVisitor accepts this extension provider.
    @Override
    public <B, R> R acceptExtensionVisitor(
        BindingTargetVisitor<B, R> visitor, ProviderInstanceBinding<? extends B> binding) {
      if (visitor instanceof MultibindingsTargetVisitor) {
        return ((MultibindingsTargetVisitor<O, R>) visitor).visit(this);
      } else {
        return visitor.visit(binding);
      }
    }

    @Override
    public boolean containsElement(Element element) {
      return bindingSelection.containsElement(element);
    }

    @Override
    public Binding<?> getActualBinding() {
      return bindingSelection.getActualBinding();
    }

    @Override
    public Binding<?> getDefaultBinding() {
      return bindingSelection.getDefaultBinding();
    }

    @Override
    public Key<O> getKey() {
      return optionalKey;
    }
  }

  /** Provides the binding for {@code java.util.Optional<T>}. */
  private static final class JavaOptionalProvider<T>
      extends CachingOptionalProvider<T, java.util.Optional<T>> {

    JavaOptionalProvider(
        BindingSelection<T> bindingSelection, Key<java.util.Optional<T>> optionalKey) {
      super(bindingSelection, optionalKey);
    }

    @Override
    java.util.Optional<T> emptyOptional() {
      return java.util.Optional.empty();
    }

    @Override
    java.util.Optional<T> ofNullable(@Nullable T value) {
      return java.util.Optional.ofNullable(value);
    }

    @Override
    MethodHandle ofNullableHandle() {
      return OPTIONAL_OF_NULLABLE_MH;
    }

    @Override
    boolean isJavaOptional() {
      return true;
    }

    private static final MethodHandle OPTIONAL_OF_NULLABLE_MH =
        InternalMethodHandles.findStaticOrDie(
            java.util.Optional.class,
            "ofNullable",
            methodType(java.util.Optional.class, Object.class));

    @Override
    public Set<Key<?>> getAlternateKeys() {
      Key<?> key = bindingSelection.getDirectKey();
      TypeLiteral<?> typeLiteral = key.getTypeLiteral();
      return ImmutableSet.of(
          (Key<?>) key.ofType(javaOptionalOfProvider(typeLiteral)),
          (Key<?>) key.ofType(javaOptionalOfJakartaProvider(typeLiteral)));
    }
  }

  /** Provides the binding for {@code java.util.Optional<Provider<T>>}. */
  private static final class JavaOptionalProviderProvider<T>
      extends RealOptionalBinderProviderWithDependencies<T, java.util.Optional<Provider<T>>> {
    private java.util.Optional<Provider<T>> value;

    JavaOptionalProviderProvider(BindingSelection<T> bindingSelection) {
      super(bindingSelection);
    }

    @Override
    void doInitialize() {
      if (bindingSelection.getBinding() == null) {
        value = java.util.Optional.empty();
      } else {
        value = java.util.Optional.of(bindingSelection.getBinding().getProvider());
      }
    }

    @Override
    protected java.util.Optional<Provider<T>> doProvision(
        InternalContext context, Dependency<?> dependency) {
      return value;
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return provisionCallback == null && value != null;
    }

    @Nullable
    @Override
    @SuppressWarnings("NullableOptional") // null signals uncached; empty Optional is a valid cache.
    java.util.Optional<Provider<T>> peekCachedInvariantValue() {
      return provisionCallback == null ? value : null;
    }

    @Override
    protected Provider<java.util.Optional<Provider<T>>> doMakeProvider(
        InjectorImpl injector, Object keyOrDependency) {
      return InternalFactory.makeProviderFor(value, this);
    }

    @Override
    @Nullable
    Object getConstantValueIfAvailable(int remainingHops) {
      if (provisionCallback != null) {
        return NOT_CONSTANT;
      } else {
        return value;
      }
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      return InternalMethodHandles.constantFactoryGetHandle(value);
    }

    @Override
    public Set<Dependency<?>> getDependencies() {
      return bindingSelection.providerDependencies();
    }
  }

  /** Provides the binding for T, conditionally installed by calling setBinding/setDefault. */
  private static final class RealDirectTypeProvider<T>
      extends RealOptionalBinderProviderWithDependencies<T, T> {
    private Key<? extends T> targetKey;

    private InternalFactory<? extends T> targetFactory;

    RealDirectTypeProvider(BindingSelection<T> bindingSelection) {
      super(bindingSelection);
    }

    @Override
    void doInitialize() {
      BindingImpl<T> targetBinding = bindingSelection.getBinding();
      // we only install this factory if they call setBinding()/setDefault() so we know that
      // targetBinding will be non-null.
      this.targetKey = targetBinding.getKey();
      this.targetFactory = targetBinding.getInternalFactory();
    }

    @Override
    protected T doProvision(InternalContext context, Dependency<?> dependency)
        throws InternalProvisionException {
      try {
        return targetFactory.get(context, dependency, true);
      } catch (InternalProvisionException ipe) {
        throw ipe.addSource(targetKey);
      }
    }

    @Nullable
    @Override
    InternalFactory<? extends T> getDelegatedTarget() {
      return provisionCallback == null ? targetFactory : null;
    }

    @Override
    Object getDelegatedHopSource() {
      return targetKey;
    }

    @Override
    protected Provider<T> doMakeProvider(InjectorImpl injector, Object keyOrDependency) {
      if (provisionCallback != null) {
        return InternalFactory.makeDefaultProvider(this, injector, keyOrDependency);
      } else {
        return InternalFactory.makeDelegatingProvider(this, injector, keyOrDependency);
      }
    }

    @Override
    @Nullable
    Object getConstantValueIfAvailable(int remainingHops) {
      if (provisionCallback != null || remainingHops <= 0) {
        return NOT_CONSTANT;
      }
      InternalFactory<? extends T> target = targetFactory;
      if (target == null) {
        return null;
      } else {
        return target.getConstantValueIfAvailable(remainingHops - 1);
      }
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      return InternalMethodHandles.catchInternalProvisionExceptionAndRethrowWithSource(
          targetFactory.getHandle(context, /* linked= */ true), targetKey);
    }

    @Override
    public ImmutableSet<Dependency<?>> getDependencies() {
      return bindingSelection.dependencies();
    }
  }

  /** Provides the binding for {@code Optional<Provider<T>>}. */
  private static final class RealOptionalProviderProvider<T>
      extends RealOptionalBinderProviderWithDependencies<T, Optional<Provider<T>>> {
    private Optional<Provider<T>> value;

    RealOptionalProviderProvider(BindingSelection<T> bindingSelection) {
      super(bindingSelection);
    }

    @Override
    void doInitialize() {
      if (bindingSelection.getBinding() == null) {
        value = Optional.absent();
      } else {
        value = Optional.of(bindingSelection.getBinding().getProvider());
      }
    }

    @Override
    protected Optional<Provider<T>> doProvision(InternalContext context, Dependency<?> dependency) {
      return value;
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return provisionCallback == null && value != null;
    }

    @Nullable
    @Override
    @SuppressWarnings(
        "NullableOptional") // null signals uncached; absent Optional is a valid cache.
    Optional<Provider<T>> peekCachedInvariantValue() {
      return provisionCallback == null ? value : null;
    }

    @Override
    protected Provider<Optional<Provider<T>>> doMakeProvider(
        InjectorImpl injector, Object keyOrDependency) {
      return InternalFactory.makeProviderFor(value, this);
    }

    @Override
    @Nullable
    Object getConstantValueIfAvailable(int remainingHops) {
      if (provisionCallback != null) {
        return NOT_CONSTANT;
      } else {
        return value;
      }
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      return InternalMethodHandles.constantFactoryGetHandle(value);
    }

    @Override
    public Set<Dependency<?>> getDependencies() {
      return bindingSelection.providerDependencies();
    }
  }

  /** Provides the binding for {@code Optional<T>}. */
  private static final class RealOptionalKeyProvider<T>
      extends CachingOptionalProvider<T, Optional<T>> {

    RealOptionalKeyProvider(BindingSelection<T> bindingSelection, Key<Optional<T>> optionalKey) {
      super(bindingSelection, optionalKey);
    }

    @Override
    Optional<T> emptyOptional() {
      return Optional.absent();
    }

    @Override
    Optional<T> ofNullable(@Nullable T value) {
      return Optional.fromNullable(value);
    }

    @Override
    MethodHandle ofNullableHandle() {
      return OPTIONAL_FROM_NULLABLE_MH;
    }

    @Override
    boolean isJavaOptional() {
      return false;
    }

    private static final MethodHandle OPTIONAL_FROM_NULLABLE_MH =
        InternalMethodHandles.findStaticOrDie(
            Optional.class, "fromNullable", methodType(Optional.class, Object.class));

    @Override
    public Set<Key<?>> getAlternateKeys() {
      Key<?> key = bindingSelection.getDirectKey();
      TypeLiteral<?> typeLiteral = key.getTypeLiteral();
      return ImmutableSet.of(
          (Key<?>) key.ofType(optionalOfProvider(typeLiteral)),
          (Key<?>) key.ofType(optionalOfJakartaProvider(typeLiteral)));
    }
  }

  /**
   * A helper object that implements the core logic for deciding what the implementation of the
   * binding will be.
   *
   * <p>This also implements the main OptionalBinderBinding logic.
   */
  private static final class BindingSelection<T> {
    private static final ImmutableSet<Dependency<?>> MODULE_DEPENDENCIES =
        ImmutableSet.<Dependency<?>>of(Dependency.get(Key.get(Injector.class)));

    @Nullable private BindingImpl<T> actualBinding;
    @Nullable private BindingImpl<T> defaultBinding;
    @Nullable private BindingImpl<T> binding;

    enum InitializationState {
      UNINITIALIZED,
      INITIALIZING,
      INITIALIZED,
    }

    private InitializationState state = InitializationState.UNINITIALIZED;
    private final Key<T> key;

    // Shared target dependency created during initialization when a target binding exists;
    // null before initialization or when the optional is absent.
    @Nullable private Dependency<?> dependency;

    /** lazily allocated, by {@link #getBindingName}. */
    private String bindingName;

    BindingSelection(Key<T> key) {
      this.key = key;
    }

    void checkNotInitialized() {
      checkConfiguration(state == InitializationState.UNINITIALIZED, "already initialized");
    }

    void initialize(InjectorImpl injector, Errors errors) throws ErrorsException {
      // Every one of our providers will call this method, so only execute the logic once.
      if (state != InitializationState.UNINITIALIZED) {
        if (state == InitializationState.INITIALIZING) {
          // The only way we can get here is if we have a recursive binding through `binding`.
          errors.recursiveBinding(key, binding.getKey());
        }
        return;
      }
      state = InitializationState.INITIALIZING;
      actualBinding = injector.getExistingBinding(getKeyForActualBinding());
      defaultBinding = injector.getExistingBinding(getKeyForDefaultBinding());
      // We should never create Jit bindings, but we can use them if some other binding created it.
      BindingImpl<T> userBinding = injector.getExistingBinding(key);
      if (actualBinding != null) {
        // TODO(sameb): Consider exposing an option that will allow
        // ACTUAL to fallback to DEFAULT if ACTUAL's provider returns null.
        // Right now, an ACTUAL binding can convert from present -> absent
        // if it's bound to a provider that returns null.
        binding = actualBinding;
      } else if (defaultBinding != null) {
        binding = defaultBinding;
      } else if (userBinding != null) {
        // If neither the actual or default is set, then we fallback
        // to the value bound to the type itself and consider that the
        // "actual binding" for the SPI.
        binding = userBinding;
        actualBinding = userBinding;
      }
      if (binding != null) {
        dependency = Dependency.get(binding.getKey());
        // If we are delegating to a binding that is delayed initialize, we need to initialize it
        // now.  This fixes ordering across multibinders which may depend on each other.
        injector.initializeBindingIfDelayed(binding, errors);
      }
      checkBindingIsNotRecursive(errors);
      state = InitializationState.INITIALIZED;
    }

    private void checkBindingIsNotRecursive(Errors errors) {
      if (binding instanceof LinkedBindingImpl) {
        LinkedBindingImpl<T> linkedBindingImpl = (LinkedBindingImpl<T>) binding;
        if (linkedBindingImpl.getLinkedKey().equals(key)) {
          // TODO: b/168656899 check for transitive recursive binding
          errors.recursiveBinding(key, linkedBindingImpl.getLinkedKey());
        }
      }
    }

    Key<T> getKeyForDefaultBinding() {
      return defaultBinding != null
          ? defaultBinding.getKey()
          : key.withAnnotation(new DefaultImpl(getBindingName()));
    }

    Key<T> getKeyForActualBinding() {
      // actualBinding falls back to userBinding (which lacks @Actual) when setBinding() was not
      // called; reuse its key only when it actually carries @Actual.
      return (actualBinding != null && actualBinding.getKey().getAnnotation() instanceof Actual)
          ? actualBinding.getKey()
          : key.withAnnotation(new ActualImpl(getBindingName()));
    }

    Key<T> getDirectKey() {
      return key;
    }

    private String getBindingName() {
      // Lazily allocated, most instantiations will never need this because they are deduped during
      // module installation.
      if (bindingName == null) {
        bindingName = Annotations.nameOf(key);
      }
      return bindingName;
    }

    BindingImpl<T> getBinding() {
      return binding;
    }

    // Provide default implementations for most of the OptionalBinderBinding interface
    BindingImpl<T> getDefaultBinding() {
      return defaultBinding;
    }

    BindingImpl<T> getActualBinding() {
      return actualBinding;
    }

    ImmutableSet<Dependency<?>> providerDependencies() {
      if (state == InitializationState.UNINITIALIZED) {
        return MODULE_DEPENDENCIES;
      } else if (binding != null) {
        return ImmutableSet.<Dependency<?>>of(Dependency.get(providerOf(binding.getKey())));
      } else {
        return ImmutableSet.of();
      }
    }

    ImmutableSet<Dependency<?>> dependencies() {
      if (state == InitializationState.UNINITIALIZED) {
        return MODULE_DEPENDENCIES;
      } else if (dependency != null) {
        return ImmutableSet.<Dependency<?>>of(dependency);
      } else {
        return ImmutableSet.of();
      }
    }

    /**
     * Returns the Dependency for the target binding, throws NoSuchElementException if no target
     * exists.
     *
     * <p>Calls to this method should typically be guarded by checking if {@link #getBinding()}
     * returns {@code null}.
     */
    Dependency<?> getDependency() {
      if (dependency == null) {
        throw new NoSuchElementException();
      }
      return dependency;
    }

    /** Implementation of {@link OptionalBinderBinding#containsElement}. */
    boolean containsElement(Element element) {
      // We contain it if the provider is us.
      if (element instanceof ProviderInstanceBinding) {
        jakarta.inject.Provider<?> providerInstance =
            ((ProviderInstanceBinding<?>) element).getUserSuppliedProvider();
        if (providerInstance instanceof RealOptionalBinderProviderWithDependencies) {
          return ((RealOptionalBinderProviderWithDependencies<?, ?>) providerInstance)
              .bindingSelection.equals(this);
        }
      }

      if (element instanceof Binding) {
        TypeLiteral<?> typeLiteral = key.getTypeLiteral();
        Key<?> elementKey = ((Binding<?>) element).getKey();
        // if it isn't one of the things we bound directly it might be an actual or default key,
        // or the javax or jakarta aliases of the optional provider.
        if (elementKey.getAnnotation() instanceof Actual) {
          return elementKey.equals(getKeyForActualBinding());
        } else if (elementKey.getAnnotation() instanceof Default) {
          return elementKey.equals(getKeyForDefaultBinding());
        } else if (elementKey.getAnnotationType() != key.getAnnotationType()) {
          return false;
        }
        Class<?> rawType = elementKey.getTypeLiteral().getRawType();
        if (rawType == java.util.Optional.class) {
          return
              elementKey.equals(key.ofType(javaOptionalOfJakartaProvider(typeLiteral)));
        } else if (rawType == Optional.class) {
          return
              elementKey.equals(key.ofType(optionalOfJakartaProvider(typeLiteral)));
        } else {
          return false;
        }
      }
      return false; // cannot match;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof BindingSelection && ((BindingSelection) o).key.equals(key);
    }

    @Override
    public int hashCode() {
      return key.hashCode();
    }
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof RealOptionalBinder
        && ((RealOptionalBinder<?>) o).bindingSelection.equals(bindingSelection);
  }

  @Override
  public int hashCode() {
    return bindingSelection.hashCode();
  }

  /** A base class for ProviderWithDependencies that need equality based on a specific object. */
  private abstract static class RealOptionalBinderProviderWithDependencies<T, P>
      extends InternalProviderInstanceBindingImpl.Factory<P> {
    protected final BindingSelection<T> bindingSelection;
    private boolean initialized = false;

    final boolean isInitialized() {
      return initialized;
    }

    RealOptionalBinderProviderWithDependencies(BindingSelection<T> bindingSelection) {
      // We need delayed initialization so we can detect jit bindings created by other bindings
      // while not also creating jit bindings ourselves.  This ensures we only pick up user bindings
      // if the binding would have existed in the injector statically.
      super(InitializationTiming.DELAYED);
      this.bindingSelection = bindingSelection;
    }

    @Override
    final void initialize(InjectorImpl injector, Errors errors) throws ErrorsException {
      if (!initialized) {
        // Note that bindingSelection.initialize has its own guard, because multiple Factory impls
        // will delegate to the same bindingSelection (intentionally). The selection has some
        // initialization, and each factory impl has other initialization that it may additionally
        // do.
        bindingSelection.initialize(injector, errors);
        doInitialize();
        initialized = true;
      }
    }

    /**
     * Initialize the factory. BindingSelection is guaranteed to be initialized at this point and
     * this will be called prior to any provisioning.
     */
    abstract void doInitialize();

    @Override
    public final Provider<P> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
      // The !initialized case typically means that an error was encountered during initialization
      if (!initialized) {
        return super.makeProvider(injector, dependency);
      }
      return doMakeProvider(injector, dependency);
    }

    @Override
    final Provider<P> makeProviderForKey(InjectorImpl injector, Key<?> key) {
      if (!initialized) {
        return super.makeProviderForKey(injector, key);
      }
      return doMakeProvider(injector, key);
    }

    abstract Provider<P> doMakeProvider(InjectorImpl injector, Object keyOrDependency);

    @Override
    public boolean equals(Object obj) {
      return obj != null
          && this.getClass() == obj.getClass()
          && bindingSelection.equals(
              ((RealOptionalBinderProviderWithDependencies<?, ?>) obj).bindingSelection);
    }

    @Override
    public int hashCode() {
      return bindingSelection.hashCode();
    }
  }

  static class DefaultImpl extends BaseAnnotation implements Default {
    public DefaultImpl(String value) {
      super(Default.class, value);
    }
  }

  static class ActualImpl extends BaseAnnotation implements Actual {
    public ActualImpl(String value) {
      super(Actual.class, value);
    }
  }

  abstract static class BaseAnnotation implements Serializable, Annotation {

    private final String value;
    private final Class<? extends Annotation> clazz;

    BaseAnnotation(Class<? extends Annotation> clazz, String value) {
      this.clazz = checkNotNull(clazz, "clazz");
      this.value = checkNotNull(value, "value");
    }

    public String value() {
      return this.value;
    }

    @Override
    public int hashCode() {
      // This is specified in java.lang.Annotation.
      return (127 * "value".hashCode()) ^ value.hashCode();
    }

    @Override
    public boolean equals(Object o) {
      // We check against each annotation type instead of BaseAnnotation
      // so that we can compare against generated annotation implementations.
      if (o instanceof Actual && clazz == Actual.class) {
        Actual other = (Actual) o;
        return value.equals(other.value());
      } else if (o instanceof Default && clazz == Default.class) {
        Default other = (Default) o;
        return value.equals(other.value());
      }
      return false;
    }

    @Override
    public String toString() {
      return "@" + clazz.getName() + (value.isEmpty() ? "" : "(value=" + value + ")");
    }

    @Override
    public Class<? extends Annotation> annotationType() {
      return clazz;
    }

    private static final long serialVersionUID = 0;
  }
}
