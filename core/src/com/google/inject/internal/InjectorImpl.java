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
import static com.google.inject.internal.Annotations.findScopeAnnotation;

import com.google.common.base.MoreObjects;
import com.google.common.base.Objects;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Multimaps;
import com.google.common.collect.Sets;
import com.google.inject.Binder;
import com.google.inject.Binding;
import com.google.inject.ConfigurationException;
import com.google.inject.ImplementedBy;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.MembersInjector;
import com.google.inject.Module;
import com.google.inject.ProvidedBy;
import com.google.inject.Provider;
import com.google.inject.Scope;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.util.SourceProvider;
import com.google.inject.spi.BindingTargetVisitor;
import com.google.inject.spi.ConvertedConstantBinding;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.HasDependencies;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.InstanceBinding;
import com.google.inject.spi.ProviderBinding;
import com.google.inject.spi.TypeConverterBinding;
import com.google.inject.util.Providers;
import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import javax.annotation.Nullable;

/**
 * Default {@link Injector} implementation.
 *
 * @author crazybob@google.com (Bob Lee)
 */
final class InjectorImpl implements Injector, Lookups, BuildInterner.Owner {
  public static final TypeLiteral<String> STRING_TYPE = TypeLiteral.get(String.class);

  /** Options that control how the injector behaves. */
  static class InjectorOptions {
    final Stage stage;
    final boolean jitDisabled;
    final boolean disableCircularProxies;
    final boolean atInjectRequired;
    final boolean exactBindingAnnotationsRequired;

    InjectorOptions(
        Stage stage,
        boolean jitDisabled,
        boolean disableCircularProxies,
        boolean atInjectRequired,
        boolean exactBindingAnnotationsRequired) {
      this.stage = stage;
      this.jitDisabled = jitDisabled;
      this.disableCircularProxies = disableCircularProxies;
      this.atInjectRequired = atInjectRequired;
      this.exactBindingAnnotationsRequired = exactBindingAnnotationsRequired;
    }

    @Override
    public String toString() {
      return MoreObjects.toStringHelper(getClass())
          .add("stage", stage)
          .add("jitDisabled", jitDisabled)
          .add("disableCircularProxies", disableCircularProxies)
          .add("atInjectRequired", atInjectRequired)
          .add("exactBindingAnnotationsRequired", exactBindingAnnotationsRequired)
          .toString();
    }
  }

  /** some limitations on what just in time bindings are allowed. */
  enum JitLimitation {
    /** does not allow just in time bindings */
    NO_JIT,
    /** allows existing just in time bindings, but does not allow new ones */
    EXISTING_JIT,
    /** allows existing just in time bindings and allows new ones to be created */
    NEW_OR_EXISTING_JIT,
  }

  private final InjectorBindingData bindingData;
  private final InjectorJitBindingData jitBindingData;
  final InjectorImpl parent;
  final InjectorOptions options;
  final InternalContext.CircularFactoryIdFactory circularFactoryIdFactory;
  @Nullable private volatile BuildInterner buildInterner;

  Lookups lookups = new DeferredLookups(this);

  /** The set of types passed to {@link #getMembersInjector} and {@link #injectMembers}. */
  final Set<TypeLiteral<?>> userRequestedMembersInjectorTypes = Sets.newConcurrentHashSet();

  InjectorImpl(
      InjectorImpl parent,
      InjectorBindingData bindingData,
      InjectorJitBindingData jitBindingData,
      InjectorOptions injectorOptions,
      @Nullable BuildInterner buildInterner) {
    this.parent = parent;
    this.bindingData = bindingData;
    this.jitBindingData = jitBindingData;
    this.options = injectorOptions;
    this.buildInterner = buildInterner;

    if (parent != null) {
      localContext = parent.localContext;
      circularFactoryIdFactory = parent.circularFactoryIdFactory;
    } else {
      // No ThreadLocal.initialValue(), as that would cause classloader leaks. See
      // https://github.com/google/guice/issues/288#issuecomment-48216933,
      // https://github.com/google/guice/issues/288#issuecomment-48216944
      localContext = new ThreadLocal<>();
      circularFactoryIdFactory = new InternalContext.CircularFactoryIdFactory();
    }
  }

  @Override
  public <T> List<Binding<T>> findBindingsByType(TypeLiteral<T> type) {
    @SuppressWarnings("unchecked") // safe because we only put matching entries into the map
    var list =
        (List<Binding<T>>)
            (List) bindingData.getIndexedExplicitBindings().get(checkNotNull(type, "type"));
    return Collections.unmodifiableList(list);
  }

  /** Returns the binding for {@code key} */
  @Override
  public <T> BindingImpl<T> getBinding(Key<T> key) {
    checkNotNull(key, "key");
    // Fast path: explicit and already-published JIT bindings need neither Errors allocation nor
    // synchronization on jitBindingData.lock().
    BindingImpl<T> explicit = bindingData.getExplicitBinding(key);
    if (explicit != null) {
      return explicit;
    }
    BindingImpl<T> publishedJit = findPublishedJitBinding(key);
    if (publishedJit != null) {
      return publishedJit;
    }
    Errors errors = new Errors(key);
    try {
      var result = getJustInTimeBindingLocked(key, errors, JitLimitation.EXISTING_JIT);
      errors.throwConfigurationExceptionIfErrorsExist();
      return result;
    } catch (ErrorsException e) {
      ConfigurationException exception =
          new ConfigurationException(errors.merge(e.getErrors()).getMessages());

      throw exception;
    }
  }

  @Override
  public <T> BindingImpl<T> getExistingBinding(Key<T> key) {
    // Check explicit bindings, i.e. bindings created by modules.
    var explicitBinding = bindingData.getExplicitBinding(checkNotNull(key, "key"));
    if (explicitBinding != null) {
      return explicitBinding;
    }
    // Check already-published JIT bindings lock-free before acquiring the hierarchy JIT lock.
    var publishedJit = findPublishedJitBinding(key);
    if (publishedJit != null) {
      return publishedJit;
    }
    synchronized (jitBindingData.lock()) {
      // See if any jit bindings have been created for this key.
      for (InjectorImpl injector = this; injector != null; injector = injector.parent) {
        var jitBinding = injector.jitBindingData.getJitBinding(key);
        if (jitBinding != null) {
          return jitBinding;
        }
      }
    }

    // If Key is a Provider, we have to see if the type it is providing exists,
    // and, if so, we have to create the binding for the provider.
    if (isProvider(key)) {
      try {
        // This is safe because isProvider above ensures that T is a Provider<?>
        @SuppressWarnings("unchecked")
        var providedKey = (Key<?>) getProvidedKey((Key) key, new Errors());
        if (getExistingBinding(providedKey) != null) {
          return getBinding(key);
        }
      } catch (ErrorsException e) {
        ConfigurationException exception = new ConfigurationException(e.getErrors().getMessages());
        throw exception;
      }
    }

    // No existing binding exists.
    return null;
  }

  /**
   * Gets a binding implementation. First, it check to see if the parent has a binding. If the
   * parent has a binding and the binding is scoped, it will use that binding. Otherwise, this
   * checks for an explicit binding. If no explicit binding is found, it looks for a just-in-time
   * binding.
   */
  <T> BindingImpl<T> getBindingOrThrow(Key<T> key, Errors errors, JitLimitation jitType)
      throws ErrorsException {
    // Check explicit bindings, i.e. bindings created by modules.
    BindingImpl<T> binding = bindingData.getExplicitBinding(key);
    if (binding != null) {
      return binding;
    }

    // Look for an on-demand binding.
    return getJustInTimeBinding(key, errors, jitType);
  }

  @Override
  public <T> Binding<T> getBinding(Class<T> type) {
    return getBinding(Key.get(checkNotNull(type, "type")));
  }

  @Override
  public Injector getParent() {
    return parent;
  }

  @Override
  public Injector createChildInjector(Iterable<? extends Module> modules) {
    return new InternalInjectorCreator().parentInjector(this).addModules(modules).build();
  }

  @Override
  public Injector createChildInjector(Module... modules) {
    return createChildInjector(ImmutableList.copyOf(modules));
  }

  InjectorBindingData getBindingData() {
    return bindingData;
  }

  InjectorJitBindingData getJitBindingData() {
    return jitBindingData;
  }

  @Override
  @Nullable
  public BuildInterner getBuildInterner() {
    return buildInterner;
  }

  void clearBuildInterner() {
    buildInterner = null;
  }

  /**
   * Walks this injector and its ancestors to find an already-published JIT binding for {@code key}
   * without acquiring {@link InjectorJitBindingData#lock()}.
   */
  @Nullable
  private <T> BindingImpl<T> findPublishedJitBinding(Key<T> key) {
    for (InjectorImpl injector = this; injector != null; injector = injector.parent) {
      BindingImpl<T> jitBinding = injector.jitBindingData.getPublishedJitBinding(key);
      if (jitBinding != null) {
        return jitBinding;
      }
    }
    return null;
  }

  /**
   * Returns {@code true} if an already-existing JIT {@code binding} for {@code key} must be
   * rejected under {@code options.jitDisabled} and {@code jitType}.
   */
  private boolean isJitDisallowedForExistingBinding(
      Key<?> key, BindingImpl<?> binding, JitLimitation jitType) {
    return options.jitDisabled
        && jitType == JitLimitation.NO_JIT
        && !(isProvider(key) || isTypeLiteral(key) || isMembersInjector(key))
        && !(binding instanceof ConvertedConstantBindingImpl);
  }

  /**
   * Returns a just-in-time binding for {@code key}, creating it if necessary.
   *
   * @throws ErrorsException if the binding could not be created.
   */
  private <T> BindingImpl<T> getJustInTimeBinding(Key<T> key, Errors errors, JitLimitation jitType)
      throws ErrorsException {
    // Lock-free fast path for already-published JIT bindings; mirrors the synchronized check below.
    BindingImpl<T> published = findPublishedJitBinding(key);
    if (published != null) {
      if (isJitDisallowedForExistingBinding(key, published, jitType)) {
        throw errors.jitDisabled(key).toException();
      } else {
        return published;
      }
    }
    return getJustInTimeBindingLocked(key, errors, jitType);
  }

  /**
   * Slow path for {@link #getJustInTimeBinding} under {@link InjectorJitBindingData#lock()} after
   * the caller has already checked explicit and lock-free published JIT bindings.
   */
  private <T> BindingImpl<T> getJustInTimeBindingLocked(
      Key<T> key, Errors errors, JitLimitation jitType) throws ErrorsException {
    synchronized (jitBindingData.lock()) {
      // first try to find a JIT binding that we've already created
      for (InjectorImpl injector = this; injector != null; injector = injector.parent) {

        var binding = injector.jitBindingData.getJitBinding(key);

        if (binding != null) {
          // If we found a JIT binding and we don't allow them,
          // fail.  (But allow bindings created through TypeConverters.)
          if (isJitDisallowedForExistingBinding(key, binding, jitType)) {
            throw errors.jitDisabled(key).toException();
          } else {
            return binding;
          }
        }
      }

      // If we previously failed creating this JIT binding and our Errors has
      // already recorded an error, then just directly throw that error.
      // We need to do this because it's possible we already cleaned up the
      // entry in jitBindings (during cleanup), and we may be trying
      // to create it again (in the case of a recursive JIT binding).
      // We need both of these guards for different reasons
      // isFailedJitBinding: We want to continue processing if we've never
      //   failed before, so that our initial error message contains
      //   as much useful information as possible about what errors exist.
      // errors.hasErrors: If we haven't already failed, then it's OK to
      //   continue processing, to make sure the ultimate error message
      //   is the correct one.
      // See: ImplicitBindingsTest#testRecursiveJitBindingsCleanupCorrectly
      // for where this guard comes into play.
      if (jitBindingData.isFailedJitBinding(key) && errors.hasErrors()) {
        throw errors.toException();
      }
      // Stage newly created bindings until top-level recursive initialization and any rollback
      // complete, so concurrent lock-free readers never observe partially initialized bindings.
      jitBindingData.beginJitCreation();
      try {
        return createJustInTimeBindingRecursive(key, errors, options.jitDisabled, jitType);
      } finally {
        jitBindingData.endJitCreation();
      }
    } // end synchronized(jitBindingData.lock())
  }

  /** Returns true if the key type is Provider (but not a subclass of Provider). */
  private static boolean isProvider(Key<?> key) {
    return key.getTypeLiteral().getRawType().equals(Provider.class);
  }

  private static boolean isTypeLiteral(Key<?> key) {
    return key.getTypeLiteral().getRawType().equals(TypeLiteral.class);
  }

  private static <T> Key<T> getProvidedKey(Key<Provider<T>> key, Errors errors)
      throws ErrorsException {
    Type providerType = key.getTypeLiteral().getType();

    // If the Provider has no type parameter (raw Provider)...
    if (!(providerType instanceof ParameterizedType)) {
      throw errors.cannotInjectRawProvider().toException();
    }

    Type entryType = ((ParameterizedType) providerType).getActualTypeArguments()[0];

    @SuppressWarnings("unchecked") // safe because T came from Key<Provider<T>>
    Key<T> providedKey = (Key<T>) key.ofType(entryType);
    return providedKey;
  }

  /** Returns true if the key type is MembersInjector (but not a subclass of MembersInjector). */
  private static boolean isMembersInjector(Key<?> key) {
    return key.getTypeLiteral().getRawType().equals(MembersInjector.class)
        && key.getAnnotationType() == null;
  }

  private <T> BindingImpl<MembersInjector<T>> createMembersInjectorBinding(
      Key<MembersInjector<T>> key, Errors errors) throws ErrorsException {
    Type membersInjectorType = key.getTypeLiteral().getType();
    if (!(membersInjectorType instanceof ParameterizedType)) {
      throw errors.cannotInjectRawMembersInjector().toException();
    }

    @SuppressWarnings("unchecked") // safe because T came from Key<MembersInjector<T>>
    TypeLiteral<T> instanceType =
        MoreTypes.canonicalizeTypeLiteral(
            (TypeLiteral<T>)
                TypeLiteral.get(
                    ((ParameterizedType) membersInjectorType).getActualTypeArguments()[0]),
            buildInterner);
    MembersInjector<T> membersInjector = membersInjectorStore.get(instanceType, errors);

    InternalFactory<MembersInjector<T>> factory =
        ConstantFactory.create(membersInjector, SourceProvider.UNKNOWN_SOURCE);

    return new InstanceBindingImpl<MembersInjector<T>>(
        this,
        key,
        SourceProvider.UNKNOWN_SOURCE,
        factory,
        ImmutableSet.<InjectionPoint>of(),
        membersInjector);
  }

  /**
   * Creates a synthetic binding to {@code Provider<T>}, i.e. a framework-created JIT binding to the
   * provider from {@code Binding<T>}.
   */
  private <T> BindingImpl<Provider<T>> createSyntheticProviderBinding(
      Key<Provider<T>> key, Errors errors) throws ErrorsException {
    Key<T> providedKey = getProvidedKey(key, errors);
    BindingImpl<T> delegate = getBindingOrThrow(providedKey, errors, JitLimitation.NO_JIT);
    return new SyntheticProviderBindingImpl<T>(this, key, delegate);
  }

  /** A framework-created JIT {@code Provider<T>} binding. */
  private static class SyntheticProviderBindingImpl<T> extends BindingImpl<Provider<T>>
      implements ProviderBinding<Provider<T>>, HasDependencies {
    final BindingImpl<T> providedBinding;

    SyntheticProviderBindingImpl(
        InjectorImpl injector, Key<Provider<T>> key, Binding<T> providedBinding) {
      super(
          injector,
          key,
          providedBinding.getSource(),
          createInternalFactory(providedBinding),
          Scoping.UNSCOPED);
      this.providedBinding = (BindingImpl<T>) providedBinding;
    }

    static <T> InternalFactory<Provider<T>> createInternalFactory(Binding<T> providedBinding) {
      // Defer calling `getProvider` until we need it, BindingImpl has an internal cache and by
      // delaying we can ensure we link to an optimized provider instance.
      return new InternalFactory<Provider<T>>() {
        @Override
        public Provider<T> get(InternalContext context, Dependency<?> dependency, boolean linked) {
          return providedBinding.getProvider();
        }

        @Override
        public Provider<Provider<T>> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
          return InternalFactory.makeProviderFor(providedBinding.getProvider(), this);
        }

        @Override
        MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
          return makeCachable(
              InternalMethodHandles.constantFactoryGetHandle(providedBinding.getProvider()));
        }
      };
    }

    @Override
    public Key<? extends T> getProvidedKey() {
      return providedBinding.getKey();
    }

    @Override
    public <V> V acceptTargetVisitor(BindingTargetVisitor<? super Provider<T>, V> visitor) {
      return visitor.visit(this);
    }

    @Override
    public void applyTo(Binder binder) {
      throw new UnsupportedOperationException("This element represents a synthetic binding.");
    }

    @Override
    public String toString() {
      return MoreObjects.toStringHelper(ProviderBinding.class)
          .add("key", getKey())
          .add("providedKey", getProvidedKey())
          .toString();
    }

    @Override
    public Set<Dependency<?>> getDependencies() {
      return ImmutableSet.<Dependency<?>>of(Dependency.get(getProvidedKey()));
    }

    @Override
    public boolean equals(Object obj) {
      if (obj instanceof SyntheticProviderBindingImpl) {
        SyntheticProviderBindingImpl<?> o = (SyntheticProviderBindingImpl<?>) obj;
        return getKey().equals(o.getKey())
            && getScoping().equals(o.getScoping())
            && Objects.equal(providedBinding, o.providedBinding);
      } else {
        return false;
      }
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(getKey(), getScoping(), providedBinding);
    }
  }

  /**
   * Converts a constant string binding to the required type.
   *
   * @return the binding if it could be resolved, or null if the binding doesn't exist
   * @throws com.google.inject.internal.ErrorsException if there was an error resolving the binding
   */
  private <T> BindingImpl<T> convertConstantStringBinding(Key<T> key, Errors errors)
      throws ErrorsException {
    // Find a constant string binding.
    Key<String> stringKey = key.ofType(STRING_TYPE);
    BindingImpl<String> stringBinding = bindingData.getExplicitBinding(stringKey);
    if (stringBinding == null || !stringBinding.isConstant()) {
      return null;
    }

    // We can't call getProvider().get() because this InstanceBinding may not have been inintialized
    // yet (because we may have been called during InternalInjectorCreator.initializeStatically and
    // instance binding validation hasn't happened yet.)
    String stringValue = ((InstanceBinding<String>) stringBinding).getInstance();
    Object source = stringBinding.getSource();

    // Find a matching type converter.
    TypeLiteral<T> type = key.getTypeLiteral();
    TypeConverterBinding typeConverterBinding =
        bindingData.getConverter(stringValue, type, errors, source);

    if (typeConverterBinding == null) {
      // No converter can handle the given type.
      return null;
    }

    // Try to convert the string. A failed conversion results in an error.
    try {
      @SuppressWarnings("unchecked") // This cast is safe because we double check below.
      T converted = (T) typeConverterBinding.getTypeConverter().convert(stringValue, type);

      if (converted == null) {
        throw errors
            .converterReturnedNull(stringValue, source, type, typeConverterBinding)
            .toException();
      }

      if (!type.getRawType().isInstance(converted)) {
        throw errors
            .conversionTypeError(stringValue, source, type, typeConverterBinding, converted)
            .toException();
      }

      return new ConvertedConstantBindingImpl<T>(
          this, key, converted, stringBinding, typeConverterBinding);
    } catch (ErrorsException e) {
      throw e;
    } catch (RuntimeException e) {
      throw errors
          .conversionError(stringValue, source, type, typeConverterBinding, e)
          .toException();
    }
  }

  private static class ConvertedConstantBindingImpl<T> extends BindingImpl<T>
      implements ConvertedConstantBinding<T> {
    final T value;
    final Provider<T> provider;
    final Binding<String> originalBinding;
    final TypeConverterBinding typeConverterBinding;

    ConvertedConstantBindingImpl(
        InjectorImpl injector,
        Key<T> key,
        T value,
        Binding<String> originalBinding,
        TypeConverterBinding typeConverterBinding) {
      super(
          injector,
          key,
          originalBinding.getSource(),
          ConstantFactory.create(value, originalBinding.getSource()),
          Scoping.UNSCOPED);
      this.value = value;
      provider = Providers.of(value);
      this.originalBinding = originalBinding;
      this.typeConverterBinding = typeConverterBinding;
    }

    @Override
    public Provider<T> getProvider() {
      return provider;
    }

    @Override
    public <V> V acceptTargetVisitor(BindingTargetVisitor<? super T, V> visitor) {
      return visitor.visit(this);
    }

    @Override
    public T getValue() {
      return value;
    }

    @Override
    public TypeConverterBinding getTypeConverterBinding() {
      return typeConverterBinding;
    }

    @Override
    public Key<String> getSourceKey() {
      return originalBinding.getKey();
    }

    @Override
    public Set<Dependency<?>> getDependencies() {
      return ImmutableSet.<Dependency<?>>of(Dependency.get(getSourceKey()));
    }

    @Override
    public void applyTo(Binder binder) {
      throw new UnsupportedOperationException("This element represents a synthetic binding.");
    }

    @Override
    public String toString() {
      return MoreObjects.toStringHelper(ConvertedConstantBinding.class)
          .add("key", getKey())
          .add("sourceKey", getSourceKey())
          .add("value", value)
          .toString();
    }

    @Override
    public boolean equals(Object obj) {
      if (obj instanceof ConvertedConstantBindingImpl) {
        ConvertedConstantBindingImpl<?> o = (ConvertedConstantBindingImpl<?>) obj;
        return getKey().equals(o.getKey())
            && getScoping().equals(o.getScoping())
            && Objects.equal(value, o.value);
      } else {
        return false;
      }
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(getKey(), getScoping(), value);
    }
  }

  <T> void initializeBinding(BindingImpl<T> binding, Errors errors) throws ErrorsException {
    if (binding instanceof DelayedInitialize) {
      ((DelayedInitialize) binding).initialize(this, errors);
    }
  }

  /** For multibinding bindings that delegate to each other. */
  <T> void initializeBindingIfDelayed(Binding<T> binding, Errors errors) throws ErrorsException {
    if (binding instanceof InternalProviderInstanceBindingImpl
        && ((InternalProviderInstanceBindingImpl) binding).getInitializationTiming()
            == InternalProviderInstanceBindingImpl.InitializationTiming.DELAYED) {
      ((DelayedInitialize) binding).initialize(this, errors);
    }
  }

  private <T> void initializeJitBinding(BindingImpl<T> binding, Errors errors)
      throws ErrorsException {
    // Put the partially constructed binding in the map a little early. This enables us to handle
    // circular dependencies. Example: FooImpl -> BarImpl -> FooImpl.
    // Note: We don't need to synchronize on jitBindingData.lock() during injector creation.
    if (binding instanceof DelayedInitialize) {
      Key<T> key = binding.getKey();
      jitBindingData.putJitBinding(key, binding);
      boolean successful = false;
      DelayedInitialize delayed = (DelayedInitialize) binding;
      try {
        delayed.initialize(this, errors);
        successful = true;
      } finally {
        if (!successful) {
          // We do not pass cb.getInternalConstructor as the second parameter
          // so that cached exceptions while constructing it get stored.
          // See TypeListenerTest#testTypeListenerThrows
          removeFailedJitBinding(binding, null);
          cleanup(binding, new HashSet<Key<?>>());
        }
      }
    }
  }

  /**
   * Iterates through the binding's dependencies to clean up any stray bindings that were leftover
   * from a failed JIT binding. This is required because the bindings are eagerly and optimistically
   * added to allow circular dependency support, so dependencies may pass where they should have
   * failed.
   */
  private boolean cleanup(BindingImpl<?> binding, Set<Key<?>> encountered) {
    boolean bindingFailed = false;
    Set<Dependency<?>> deps = getInternalDependencies(binding);
    for (Dependency<?> dep : deps) {
      Key<?> depKey = dep.getKey();
      InjectionPoint ip = dep.getInjectionPoint();
      if (encountered.add(depKey)) { // only check if we haven't looked at this key yet
        var depBinding = jitBindingData.getJitBinding(depKey);
        if (depBinding != null) { // if the binding still exists, validate
          boolean failed = cleanup(depBinding, encountered); // if children fail, we fail
          if (depBinding instanceof ConstructorBindingImpl) {
            ConstructorBindingImpl<?> ctorBinding = (ConstructorBindingImpl<?>) depBinding;
            ip = ctorBinding.getInternalConstructor();
            if (!ctorBinding.isInitialized()) {
              failed = true;
            }
          }
          if (failed) {
            removeFailedJitBinding(depBinding, ip);
            bindingFailed = true;
          }
        } else if (bindingData.getExplicitBinding(depKey) == null) {
          // ignore keys if they were explicitly bound, but if neither JIT
          // nor explicit, it's also invalid & should let parent know.
          bindingFailed = true;
        }
      }
    }
    return bindingFailed;
  }

  /** Cleans up any state that may have been cached when constructing the JIT binding. */
  private void removeFailedJitBinding(Binding<?> binding, InjectionPoint ip) {
    jitBindingData.addFailedJitBinding(binding.getKey());
    // Be careful cleaning up constructors & jitBindings -- we can't remove
    // from `jitBindings` if we're still in the process of loading this constructor,
    // otherwise we can re-enter the constructor's cache and attempt to load it
    // while already loading it.  See issues:
    // - https://github.com/google/guice/pull/1633
    // - https://github.com/google/guice/issues/785
    // - https://github.com/google/guice/pull/1389
    // - https://github.com/google/guice/pull/1394
    // (Note: there may be a better way to do this that avoids the need for the `isLoading`
    //  conditional, but due to the recursive nature of JIT loading and the way we allow partially
    //  initialized JIT bindings [to support circular dependencies], there's no other great way
    //  that I could figure out.)
    if (ip == null || !constructors.isLoading(ip)) {
      jitBindingData.removeJitBinding(binding.getKey());
    }
    if (ip != null && !constructors.isLoading(ip)) {
      constructors.remove(ip);
    }
    membersInjectorStore.remove(binding.getKey().getTypeLiteral());
    provisionListenerStore.remove(binding);
  }

  /** Safely gets the dependencies of possibly not initialized bindings. */
  private Set<Dependency<?>> getInternalDependencies(BindingImpl<?> binding) {
    if (binding instanceof ConstructorBindingImpl) {
      return ((ConstructorBindingImpl<?>) binding).getInternalDependencies();
    } else if (binding instanceof HasDependencies) {
      return ((HasDependencies) binding).getDependencies();
    } else {
      return ImmutableSet.of();
    }
  }

  /**
   * Creates a binding for an injectable type with the given scope. Looks for a scope on the type if
   * none is specified.
   */
  <T> BindingImpl<T> createUninitializedBinding(
      Key<T> key,
      Scoping scoping,
      Object source,
      Errors errors,
      boolean jitBinding,
      Consumer<CreationListener> creationListenerCallback)
      throws ErrorsException {
    Class<?> rawType = key.getTypeLiteral().getRawType();

    ImplementedBy implementedBy = rawType.getAnnotation(ImplementedBy.class);

    // Don't try to inject arrays or enums annotated with @ImplementedBy.
    if (rawType.isArray() || (rawType.isEnum() && implementedBy != null)) {
      throw errors.missingImplementationWithHint(key, this).toException();
    }

    // Handle TypeLiteral<T> by binding the inner type
    if (rawType == TypeLiteral.class) {
      @SuppressWarnings("unchecked") // we have to fudge the inner type as Object
      BindingImpl<T> binding =
          (BindingImpl<T>) createTypeLiteralBinding((Key<TypeLiteral<Object>>) key, errors);
      return binding;
    }

    // Handle @ImplementedBy
    if (implementedBy != null) {
      Annotations.checkForMisplacedScopeAnnotations(rawType, source, errors);
      return createImplementedByBinding(
          key, scoping, implementedBy, errors, creationListenerCallback);
    }

    // Handle @ProvidedBy.
    ProvidedBy providedBy = rawType.getAnnotation(ProvidedBy.class);
    if (providedBy != null) {
      Annotations.checkForMisplacedScopeAnnotations(rawType, source, errors);
      return createProvidedByBinding(key, scoping, providedBy, errors);
    }

    return ConstructorBindingImpl.create(
        this,
        key,
        null, /* use default constructor */
        source,
        scoping,
        errors,
        jitBinding && options.jitDisabled,
        options.atInjectRequired);
  }

  /**
   * Converts a binding for a {@code Key<TypeLiteral<T>>} to the value {@code TypeLiteral<T>}. It's
   * a bit awkward because we have to pull out the inner type in the type literal.
   */
  private <T> BindingImpl<TypeLiteral<T>> createTypeLiteralBinding(
      Key<TypeLiteral<T>> key, Errors errors) throws ErrorsException {
    Type typeLiteralType = key.getTypeLiteral().getType();
    if (!(typeLiteralType instanceof ParameterizedType)) {
      throw errors.cannotInjectRawTypeLiteral().toException();
    }

    ParameterizedType parameterizedType = (ParameterizedType) typeLiteralType;
    Type innerType = parameterizedType.getActualTypeArguments()[0];

    // this is unforunate. We don't support building TypeLiterals for type variable like 'T'. If
    // this proves problematic, we can probably fix TypeLiteral to support type variables
    if (!(innerType instanceof Class)
        && !(innerType instanceof GenericArrayType)
        && !(innerType instanceof ParameterizedType)) {
      throw errors.cannotInjectTypeLiteralOf(innerType).toException();
    }

    @SuppressWarnings("unchecked") // by definition, innerType == T, so this is safe
    TypeLiteral<T> value =
        MoreTypes.canonicalizeTypeLiteral(
            (TypeLiteral<T>) TypeLiteral.get(innerType), buildInterner);
    InternalFactory<TypeLiteral<T>> factory =
        ConstantFactory.create(value, SourceProvider.UNKNOWN_SOURCE);
    return new InstanceBindingImpl<TypeLiteral<T>>(
        this,
        key,
        SourceProvider.UNKNOWN_SOURCE,
        factory,
        ImmutableSet.<InjectionPoint>of(),
        value);
  }

  /** Creates a binding for a type annotated with @ProvidedBy. */
  <T> BindingImpl<T> createProvidedByBinding(
      Key<T> key, Scoping scoping, ProvidedBy providedBy, Errors errors) throws ErrorsException {
    Class<?> rawType = key.getTypeLiteral().getRawType();
    Class<? extends jakarta.inject.Provider<?>> providerType = providedBy.value();

    // Make sure it's not the same type. TODO: Can we check for deeper loops?
    if (providerType == rawType) {
      throw errors.recursiveProviderType().toException();
    }

    // if no scope is specified, look for a scoping annotation on the raw type
    if (!scoping.isExplicitlyScoped()) {
      int numErrorsBefore = errors.size();
      Class<? extends Annotation> scopeAnnotation = findScopeAnnotation(errors, rawType);
      if (scopeAnnotation != null) {
        scoping =
            Scoping.makeInjectable(
                Scoping.forAnnotation(scopeAnnotation), this, errors.withSource(rawType));
      }
      errors.throwIfNewErrors(numErrorsBefore);
    }

    // Assume the provider provides an appropriate type. We double check at runtime.
    @SuppressWarnings("unchecked")
    Key<? extends Provider<T>> providerKey =
        MoreTypes.canonicalizeKey(
            (Key<? extends Provider<T>>) Key.get(providerType), buildInterner);
    ProvidedByInternalFactory<T> internalFactory =
        new ProvidedByInternalFactory<T>(
            rawType, providerType, providerKey, circularFactoryIdFactory.next());
    Object source = rawType;
    BindingImpl<T> binding =
        LinkedProviderBindingImpl.createWithInitializer(
            this,
            key,
            source,
            Scoping.<T>scope(key, this, internalFactory, source, scoping),
            scoping,
            providerKey,
            internalFactory);
    internalFactory.setProvisionListenerCallback(provisionListenerStore.get(binding));
    return binding;
  }

  /** Creates a binding for a type annotated with @ImplementedBy. */
  private <T> BindingImpl<T> createImplementedByBinding(
      Key<T> key,
      Scoping scoping,
      ImplementedBy implementedBy,
      Errors errors,
      Consumer<CreationListener> creationListenerCallback)
      throws ErrorsException {
    Class<?> rawType = key.getTypeLiteral().getRawType();
    Class<?> implementationType = implementedBy.value();

    // Make sure it's not the same type. TODO: Can we check for deeper cycles?
    if (implementationType == rawType) {
      throw errors.recursiveImplementationType().toException();
    }

    // Make sure implementationType extends type.
    if (!rawType.isAssignableFrom(implementationType)) {
      throw errors.notASubtype(implementationType, rawType).toException();
    }

    @SuppressWarnings("unchecked") // After the preceding check, this cast is safe.
    Class<? extends T> subclass = (Class<? extends T>) implementationType;

    // Look up the target binding.
    final Key<? extends T> targetKey = MoreTypes.canonicalizeKey(Key.get(subclass), buildInterner);
    Object source = rawType;
    FactoryProxy<T> factory = new FactoryProxy<>(this, key, targetKey, source);
    // Notify any callbacks that we have a new CreationListener that needs to be notified.
    creationListenerCallback.accept(factory);
    return new LinkedBindingImpl<T>(
        this,
        key,
        source,
        Scoping.<T>scope(key, this, factory, source, scoping),
        scoping,
        targetKey);
  }

  /**
   * Attempts to create a just-in-time binding for {@code key} in the root injector, falling back to
   * other ancestor injectors until this injector is tried.
   */
  private <T> BindingImpl<T> createJustInTimeBindingRecursive(
      Key<T> key, Errors errors, boolean jitDisabled, JitLimitation jitType)
      throws ErrorsException {
    // ask the parent to create the JIT binding
    if (parent != null) {
      if (jitType == JitLimitation.NEW_OR_EXISTING_JIT
          && jitDisabled
          && !parent.options.jitDisabled) {
        // If the binding would be forbidden here but allowed in a parent, report an error instead
        throw errors.jitDisabledInParent(key).toException();
      }

      try {
        return parent.createJustInTimeBindingRecursive(
            key,
            new Errors(),
            jitDisabled,
            parent.options.jitDisabled ? JitLimitation.NO_JIT : jitType);
      } catch (ErrorsException ignored) {
        // If JIT binding creation failed in parent injector(s), create the JIT binding in this
        // injector instead.
      }
    }

    // Retrieve the sources before checking for banned key to guard against sources becoming null
    // due to a full GC happening after calling jitBindingData.isBanned and
    // state.getSourcesForBannedKey.
    // TODO(user): Consolidate these two APIs.
    Set<Object> sources = jitBindingData.getSourcesForBannedKey(key);
    if (jitBindingData.isBannedKey(key)) {
      throw errors.childBindingAlreadySet(key, sources).toException();
    }

    key =
        MoreTypes.canonicalizeKey(
            key, buildInterner); // before storing the key long-term, canonicalize it.
    BindingImpl<T> binding = createJustInTimeBinding(key, errors, jitDisabled, jitType);
    jitBindingData.banKeyInParent(key, bindingData, binding.getSource());
    jitBindingData.putJitBinding(key, binding);
    return binding;
  }

  /**
   * Returns a new just-in-time binding created by resolving {@code key}. The strategies used to
   * create just-in-time bindings are:
   *
   * <ol>
   *   <li>Internalizing Providers. If the requested binding is for {@code Provider<T>}, we delegate
   *       to the binding for {@code T}.
   *   <li>Converting constants.
   *   <li>ImplementedBy and ProvidedBy annotations. Only for unannotated keys.
   *   <li>The constructor of the raw type. Only for unannotated keys.
   * </ol>
   *
   * @throws com.google.inject.internal.ErrorsException if the binding cannot be created.
   */
  private <T> BindingImpl<T> createJustInTimeBinding(
      Key<T> key, Errors errors, boolean jitDisabled, JitLimitation jitType)
      throws ErrorsException {
    int numErrorsBefore = errors.size();

    // Retrieve the sources before checking for a banned key to guard against sources becoming null
    // due to a full GC happening after calling jitBindingData.isBanned and
    // jitBindingData.getSourcesForBannedKey.
    // TODO(user): Consolidate these two APIs.
    Set<Object> sources = jitBindingData.getSourcesForBannedKey(key);
    if (jitBindingData.isBannedKey(key)) {
      throw errors.childBindingAlreadySet(key, sources).toException();
    }

    // Handle cases where T is a Provider<?>.
    if (isProvider(key)) {
      // These casts are safe. We know T extends Provider<X> and that given Key<Provider<X>>,
      // createSyntheticProviderBinding() will return BindingImpl<Provider<X>>.
      @SuppressWarnings("unchecked")
      BindingImpl<T> binding = (BindingImpl<T>) createSyntheticProviderBinding((Key) key, errors);
      return binding;
    }

    // Handle cases where T is a MembersInjector<?>
    if (isMembersInjector(key)) {
      // These casts are safe. T extends MembersInjector<X> and that given Key<MembersInjector<X>>,
      // createMembersInjectorBinding() will return BindingImpl<MembersInjector<X>>.
      @SuppressWarnings("unchecked")
      BindingImpl<T> binding = (BindingImpl<T>) createMembersInjectorBinding((Key) key, errors);
      return binding;
    }

    // Try to convert a constant string binding to the requested type.
    BindingImpl<T> convertedBinding = convertConstantStringBinding(key, errors);
    if (convertedBinding != null) {
      return convertedBinding;
    }

    if (!isTypeLiteral(key) && jitDisabled && jitType != JitLimitation.NEW_OR_EXISTING_JIT) {
      throw errors.jitDisabled(key).toException();
    }

    // If the key has an annotation...
    if (key.getAnnotationType() != null) {
      // Look for a binding without annotation attributes or return null.
      if (key.hasAttributes() && !options.exactBindingAnnotationsRequired) {
        try {
          Errors ignored = new Errors();
          return getBindingOrThrow(key.withoutAttributes(), ignored, JitLimitation.NO_JIT);
        } catch (ErrorsException ignored) {
          // throw with a more appropriate message below
        }
      }
      throw errors.missingImplementationWithHint(key, this).toException();
    }

    Object source = key.getTypeLiteral().getRawType();
    // Notify the creationListener right away, because we're going to recursively create JIT
    // bindings on-demand.
    BindingImpl<T> binding =
        createUninitializedBinding(
            key,
            Scoping.UNSCOPED,
            source,
            errors,
            true,
            creationListener -> creationListener.notify(errors));
    errors.throwIfNewErrors(numErrorsBefore);
    initializeJitBinding(binding, errors);
    return binding;
  }

  <T> InternalFactory<? extends T> getInternalFactory(
      Key<T> key, Errors errors, JitLimitation jitType) throws ErrorsException {
    return getBindingOrThrow(key, errors, jitType).getInternalFactory();
  }

  @Override
  public Map<Key<?>, Binding<?>> getBindings() {
    return bindingData.getExplicitBindingsThisLevel();
  }

  @Override
  public Map<Key<?>, Binding<?>> getAllBindings() {
    synchronized (jitBindingData.lock()) {
      return new ImmutableMap.Builder<Key<?>, Binding<?>>()
          .putAll(bindingData.getExplicitBindingsThisLevel())
          .putAll(jitBindingData.getJitBindings())
          .buildOrThrow();
    }
  }

  @Override
  public Map<Class<? extends Annotation>, Scope> getScopeBindings() {
    return ImmutableMap.copyOf(bindingData.getScopes());
  }

  @Override
  public Set<TypeConverterBinding> getTypeConverterBindings() {
    return ImmutableSet.copyOf(bindingData.getConvertersThisLevel());
  }

  @Override
  public List<Element> getElements() {
    ImmutableList.Builder<Element> elements = ImmutableList.builder();
    elements.addAll(getAllBindings().values());
    elements.addAll(bindingData.getProviderLookupsThisLevel());
    elements.addAll(bindingData.getConvertersThisLevel());
    elements.addAll(bindingData.getScopeBindingsThisLevel());
    elements.addAll(bindingData.getTypeListenerBindingsThisLevel());
    elements.addAll(bindingData.getProvisionListenerBindingsThisLevel());
    elements.addAll(bindingData.getScannerBindingsThisLevel());
    elements.addAll(bindingData.getStaticInjectionRequestsThisLevel());
    elements.addAll(bindingData.getMembersInjectorLookupsThisLevel());
    elements.addAll(bindingData.getInjectionRequestsThisLevel());
    elements.addAll(bindingData.getInterceptorBindingsThisLevel());

    return elements.build();
  }

  @Override
  public Map<TypeLiteral<?>, List<InjectionPoint>> getAllMembersInjectorInjectionPoints() {
    // Note, this is a safe cast per the ListMultimap javadocs.
    // We could use Multimaps.asMap to avoid the cast, but unfortunately it's a @Beta method.
    @SuppressWarnings("unchecked")
    Map<TypeLiteral<?>, List<InjectionPoint>> res =
        (Map<TypeLiteral<?>, List<InjectionPoint>>)
            (Map<TypeLiteral<?>, ?>)
                ImmutableListMultimap.copyOf(
                        Multimaps.filterKeys(
                            membersInjectorStore.getAllInjectionPoints(),
                            userRequestedMembersInjectorTypes::contains))
                    .asMap();
    return res;
  }

  /** Returns parameter injectors, or {@code null} if there are no parameters. */
  SingleParameterInjector<?>[] getParametersInjectors(List<Dependency<?>> parameters, Errors errors)
      throws ErrorsException {
    return getParametersInjectors(parameters, null, errors);
  }

  /** Returns scoped parameter injectors for an injectable constructor. */
  SingleParameterInjector<?>[] getConstructorParameterInjectors(
      InjectionPoint injectionPoint, Errors errors) throws ErrorsException {
    Constructor<?> constructor = (Constructor<?>) injectionPoint.getMember();
    return getParametersInjectors(
        injectionPoint.getDependencies(), constructor.getParameterAnnotations(), errors);
  }

  private SingleParameterInjector<?>[] getParametersInjectors(
      List<Dependency<?>> parameters,
      @Nullable Annotation[][] parameterAnnotations,
      Errors errors)
      throws ErrorsException {
    if (parameters.isEmpty()) {
      return null;
    }

    int numErrorsBefore = errors.size();
    SingleParameterInjector<?>[] result = new SingleParameterInjector<?>[parameters.size()];
    Map<Class<? extends Annotation>, Map<Key<?>, InternalFactory<?>>> scopedFactories =
        parameterAnnotations == null ? null : new HashMap<>();
    for (int i = 0; i < parameters.size(); i++) {
      Dependency<?> parameter = parameters.get(i);
      try {
        Errors parameterErrors = errors.withSource(parameter);
        result[i] =
            parameterAnnotations == null
                ? createParameterInjector(parameter, parameterErrors)
                : createConstructorParameterInjector(
                    parameter, parameterAnnotations[i], scopedFactories, parameterErrors);
      } catch (ErrorsException rethrownBelow) {
        // rethrown below
      }
    }

    errors.throwIfNewErrors(numErrorsBefore);
    return result;
  }

  private <T> SingleParameterInjector<T> createConstructorParameterInjector(
      Dependency<T> dependency,
      Annotation[] parameterAnnotations,
      Map<Class<? extends Annotation>, Map<Key<?>, InternalFactory<?>>> scopedFactories,
      Errors errors)
      throws ErrorsException {
    int numErrorsBefore = errors.size();
    Class<? extends Annotation> scopeAnnotation =
        findScopeAnnotation(errors, parameterAnnotations);
    errors.throwIfNewErrors(numErrorsBefore);
    if (scopeAnnotation == null) {
      return createParameterInjector(dependency, errors);
    }

    return new SingleParameterInjector<>(
        dependency, getScopedFactory(dependency, scopeAnnotation, scopedFactories, errors));
  }

  /**
   * Returns a factory for {@code dependency} that's scoped by {@code scopeAnnotation}, reusing an
   * existing scoped factory from {@code scopedFactories} if one was already created for the same
   * scope annotation and key (e.g. for another parameter or field sharing the same declaring
   * element).
   */
  <T> InternalFactory<? extends T> getScopedFactory(
      Dependency<T> dependency,
      Class<? extends Annotation> scopeAnnotation,
      Map<Class<? extends Annotation>, Map<Key<?>, InternalFactory<?>>> scopedFactories,
      Errors errors)
      throws ErrorsException {
    Map<Key<?>, InternalFactory<?>> factoriesForScope =
        scopedFactories.computeIfAbsent(scopeAnnotation, unused -> new HashMap<>());
    InternalFactory<?> scopedFactory = factoriesForScope.get(dependency.getKey());
    if (scopedFactory == null) {
      int numErrorsBefore = errors.size();
      Scoping scoping =
          Scoping.makeInjectable(Scoping.forAnnotation(scopeAnnotation), this, errors);
      errors.throwIfNewErrors(numErrorsBefore);

      BindingImpl<? extends T> binding =
          getBindingOrThrow(dependency.getKey(), errors, JitLimitation.NO_JIT);

      Key<T> privateKey =
          Key.get(dependency.getKey().getTypeLiteral(), UniqueAnnotations.create());
      scopedFactory =
          Scoping.scope(
              privateKey, this, binding.getInternalFactory(), dependency, scoping);
      factoriesForScope.put(dependency.getKey(), scopedFactory);
    }

    @SuppressWarnings("unchecked") // The factory was created for this dependency key.
    InternalFactory<? extends T> typedScopedFactory =
        (InternalFactory<? extends T>) scopedFactory;
    return typedScopedFactory;
  }

  <T> SingleParameterInjector<T> createParameterInjector(
      final Dependency<T> dependency, final Errors errors) throws ErrorsException {
    BindingImpl<? extends T> binding =
        getBindingOrThrow(dependency.getKey(), errors, JitLimitation.NO_JIT);
    return new SingleParameterInjector<T>(dependency, binding);
  }

  /**
   * Returns the factory for an injectable field, honoring any scope annotation on the field. The
   * {@code scopedFactories} map is shared across the fields (and methods) of a single declaring
   * type, so that multiple fields scoped by the same annotation and requesting the same key reuse
   * one scoped instance, mirroring the behavior for scoped constructor parameters.
   */
  <T> InternalFactory<? extends T> getFieldFactory(
      Dependency<T> dependency,
      Annotation[] fieldAnnotations,
      Map<Class<? extends Annotation>, Map<Key<?>, InternalFactory<?>>> scopedFactories,
      Errors errors)
      throws ErrorsException {
    int numErrorsBefore = errors.size();
    Class<? extends Annotation> scopeAnnotation = findScopeAnnotation(errors, fieldAnnotations);
    errors.throwIfNewErrors(numErrorsBefore);
    if (scopeAnnotation == null) {
      return getBindingOrThrow(dependency.getKey(), errors, JitLimitation.NO_JIT)
          .getInternalFactory();
    }
    return getScopedFactory(dependency, scopeAnnotation, scopedFactories, errors);
  }

  /** Cached constructor injectors for each type */
  final ConstructorInjectorStore constructors = new ConstructorInjectorStore(this);

  /** Cached field and method injectors for each type. */
  MembersInjectorStore membersInjectorStore;

  /** Cached provision listener callbacks for each key. */
  ProvisionListenerCallbackStore provisionListenerStore;

  @Override
  @SuppressWarnings({
    "unchecked",
    "rawtypes"
  }) // the members injector type is consistent with instance's type
  public void injectMembers(Object instance) {
    MembersInjector membersInjector = getMembersInjector(instance.getClass());
    membersInjector.injectMembers(instance);
  }

  @Override
  public <T> MembersInjector<T> getMembersInjector(TypeLiteral<T> typeLiteral) {
    checkNotNull(typeLiteral, "typeLiteral");
    userRequestedMembersInjectorTypes.add(typeLiteral);

    Errors errors = new Errors(typeLiteral);
    try {
      return membersInjectorStore.get(typeLiteral, errors);
    } catch (ErrorsException e) {
      ConfigurationException exception =
          new ConfigurationException(errors.merge(e.getErrors()).getMessages());
      throw exception;
    }
  }

  @Override
  public <T> MembersInjector<T> getMembersInjector(Class<T> type) {
    return getMembersInjector(TypeLiteral.get(type));
  }

  @Override
  public <T> Provider<T> getProvider(Class<T> type) {
    return getProvider(Key.get(checkNotNull(type, "type")));
  }

  @Override
  public <T> Provider<T> getProvider(final Key<T> key) {
    checkNotNull(key, "key");
    // Fast path: explicit and allowed published JIT bindings avoid Errors allocation and locking.
    BindingImpl<T> explicit = bindingData.getExplicitBinding(key);
    if (explicit != null) {
      return explicit.getProvider();
    }
    BindingImpl<T> publishedJit = findPublishedJitBinding(key);
    if (publishedJit != null
        && !isJitDisallowedForExistingBinding(key, publishedJit, JitLimitation.NO_JIT)) {
      return publishedJit.getProvider();
    }
    Errors errors = new Errors(key);
    try {
      // Access off the BindingImpl to leverage the cached provider.
      Provider<T> result =
          getJustInTimeBindingLocked(key, errors, JitLimitation.NO_JIT).getProvider();
      errors.throwIfNewErrors(0);
      return result;
    } catch (ErrorsException e) {
      ConfigurationException exception =
          new ConfigurationException(errors.merge(e.getErrors()).getMessages());
      throw exception;
    }
  }

  // A special implementation for BindingImpl to break a recursive dependency with getProvider so
  // that getProvider can leverage the cache inside BindingImpl
  <T> Provider<T> getProviderForBindingImpl(Key<T> key) {
    Errors errors = new Errors(key);
    try {
      return getProviderOrThrow(BuildInterner.getDependency(buildInterner, key), errors);
    } catch (ErrorsException e) {
      ConfigurationException exception =
          new ConfigurationException(errors.merge(e.getErrors()).getMessages());
      throw exception;
    }
  }

  // Used by LookupProcessor to satisfy delegates.
  <T> Provider<T> getProviderOrThrow(Dependency<T> dependency, Errors errors)
      throws ErrorsException {
    var key = dependency.getKey();
    BindingImpl<T> binding = getBindingOrThrow(key, errors, JitLimitation.NO_JIT);
    @SuppressWarnings("unchecked") // safe because Providers are covariant.
    Provider<T> provider =
        (Provider<T>) binding.getInternalFactory().makeProvider(this, dependency);
    return provider;
  }

  @Override
  public <T> T getInstance(Key<T> key) {
    return getProvider(key).get();
  }

  @Override
  public <T> T getInstance(Class<T> type) {
    return getProvider(type).get();
  }

  /**
   * Holds Object[] as a mutable wrapper, rather than InternalContext, since array operations are
   * faster than ThreadLocal.set() / .get() operations.
   *
   * <p>Holds Object[] rather than InternalContext[], since localContext never gets cleaned up at
   * any point. This could lead to problems when, for example, an OSGI application is reloaded, the
   * InjectorImpl is destroyed, but the thread that the injector runs on is kept alive. In such a
   * case, ThreadLocal itself would hold on to a reference to localContext, which would hold on to
   * the old InternalContext.class object, which would hold on to the old classloader that loaded
   * that class, and so on.
   */
  private final ThreadLocal<Object[]> localContext;

  /** Only to be called by the {@link SingletonScope} provider. */
  @Nullable
  InternalContext getLocalContext() {
    Object[] reference = localContext.get();
    return reference == null ? null : (InternalContext) reference[0];
  }

  /**
   * Looks up thread local context and {@link InternalContext#enter() enters} it or creates a new
   * context if necessary.
   *
   * <p>All callers of this are responsible for calling {@link InternalContext#close()}. Typical
   * usage should look like:
   *
   * <pre>{@code
   * InternalContext ctx = injector.enterContext();
   * try {
   *   ... use ctx ...
   * } finally {
   *   ctx.close();
   * }
   * }</pre>
   */
  InternalContext enterContext() {
    Object[] reference = localContext.get();
    if (reference == null) {
      reference = new Object[1];
      localContext.set(reference);
    }
    InternalContext ctx = (InternalContext) reference[0];
    if (ctx == null) {
      // Construction depends on the `disableCircularProxies` option which means that every factory
      // that shares the context will also share the same value for `disableCircularProxies`
      // regardless of the options of the injector that created the factory.
      reference[0] = ctx = InternalContext.create(options.disableCircularProxies, reference);
    } else {
      ctx.enter();
    }
    return ctx;
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(Injector.class)
        .add("bindings", bindingData.getExplicitBindingsThisLevel().values())
        .toString();
  }
}
