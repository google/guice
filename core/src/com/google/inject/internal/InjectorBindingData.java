/*
 * Copyright (C) 2008 Google Inc.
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

import com.google.common.base.Preconditions;
import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.inject.Binding;
import com.google.inject.Key;
import com.google.inject.Scope;
import com.google.inject.TypeLiteral;
import com.google.inject.spi.InjectionRequest;
import com.google.inject.spi.InterceptorBinding;
import com.google.inject.spi.MembersInjectorLookup;
import com.google.inject.spi.ModuleAnnotatedMethodScannerBinding;
import com.google.inject.spi.ProviderLookup;
import com.google.inject.spi.ProvisionListenerBinding;
import com.google.inject.spi.ScopeBinding;
import com.google.inject.spi.StaticInjectionRequest;
import com.google.inject.spi.TypeConverterBinding;
import com.google.inject.spi.TypeListenerBinding;
import java.lang.annotation.Annotation;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * A container that stores an injector's binding data. This excludes JIT binding data, which is
 * stored in {@link InjectorJitBindingData}.
 *
 * @author jessewilson@google.com (Jesse Wilson)
 */
class InjectorBindingData {

  /** The parent injector's {@link InjectorBindingData}, or {@code null} for root injectors. */
  @Nullable private final InjectorBindingData parent;

  /**
   * Mutable explicit bindings map allocated lazily during injector construction (using a {@link
   * java.util.LinkedHashMap} to preserve module declaration order) and compacted into an {@link
   * ImmutableMap} by {@link #compactAfterBuild()}.
   */
  @Nullable private Map<Key<?>, Binding<?>> explicitBindingsMutable;

  /**
   * Published view of explicit bindings at this injector level. Volatile so {@link
   * #compactAfterBuild()} safely publishes compacted explicit bindings to reader threads.
   */
  private volatile Map<Key<?>, Binding<?>> explicitBindings = ImmutableMap.of();

  // Auxiliary collections are lazily allocated so empty child injectors retain zero collection
  // overhead, and compacted to immutable collections once injector creation completes.
  @Nullable private Map<Class<? extends Annotation>, ScopeBinding> scopes;
  @Nullable private Set<ProviderLookup<?>> providerLookups;
  @Nullable private Set<StaticInjectionRequest> staticInjectionRequests;
  @Nullable private Set<MembersInjectorLookup<?>> membersInjectorLookups;
  @Nullable private Set<InjectionRequest<?>> injectionRequests;
  @Nullable private List<TypeConverterBinding> converters;
  @Nullable private List<InterceptorBinding> interceptorBindings;
  @Nullable private List<TypeListenerBinding> typeListenerBindings;
  @Nullable private List<ProvisionListenerBinding> provisionListenerBindings;
  @Nullable private List<ModuleAnnotatedMethodScannerBinding> scannerBindings;

  /**
   * Lazily cached immutable snapshot of interceptor bindings (including ancestors), invalidated if
   * another interceptor binding is added at this level.
   */
  @Nullable private volatile ImmutableList<InterceptorBinding> cachedInterceptorBindings;

  /**
   * Temporary explicit-binding type index used only while {@link InternalInjectorCreator#build()}
   * is active; cleared by {@link #finishBuild()} once injector creation completes so steady-state
   * injectors retain zero secondary index overhead. Synchronized on {@code this} once concurrent
   * readers are active.
   */
  @Nullable private ListMultimap<TypeLiteral<?>, Binding<?>> indexedExplicitBindings;

  private boolean compacted;
  private volatile boolean buildCompleted;

  InjectorBindingData(Optional<InjectorBindingData> parent) {
    this.parent = parent.orElse(null);
  }

  public Optional<InjectorBindingData> parent() {
    return Optional.ofNullable(parent);
  }

  @SuppressWarnings("unchecked") // we only put in BindingImpls that match their key types
  public <T> BindingImpl<T> getExplicitBinding(Key<T> key) {
    Binding<?> binding = explicitBindings.get(key);
    if (binding == null && parent != null) {
      return parent.getExplicitBinding(key);
    } else {
      return (BindingImpl<T>) binding;
    }
  }

  public Map<Key<?>, Binding<?>> getExplicitBindingsThisLevel() {
    return explicitBindings;
  }

  private void checkNotCompacted() {
    Preconditions.checkState(!compacted, "InjectorBindingData has already been compacted");
  }

  public void putBinding(Key<?> key, BindingImpl<?> binding) {
    checkNotCompacted();
    if (explicitBindingsMutable == null) {
      explicitBindingsMutable = Maps.newLinkedHashMap();
      explicitBindings = Collections.unmodifiableMap(explicitBindingsMutable);
    }
    explicitBindingsMutable.put(key, binding);
    if (indexedExplicitBindings != null) {
      indexedExplicitBindings = null;
    }
  }

  public void putProviderLookup(ProviderLookup<?> lookup) {
    checkNotCompacted();
    if (providerLookups == null) {
      providerLookups = Sets.newLinkedHashSet();
    }
    providerLookups.add(lookup);
  }

  public Set<ProviderLookup<?>> getProviderLookupsThisLevel() {
    return providerLookups == null ? ImmutableSet.of() : providerLookups;
  }

  public void putStaticInjectionRequest(StaticInjectionRequest staticInjectionRequest) {
    checkNotCompacted();
    if (staticInjectionRequests == null) {
      staticInjectionRequests = Sets.newLinkedHashSet();
    }
    staticInjectionRequests.add(staticInjectionRequest);
  }

  public Set<StaticInjectionRequest> getStaticInjectionRequestsThisLevel() {
    return staticInjectionRequests == null ? ImmutableSet.of() : staticInjectionRequests;
  }

  public void putInjectionRequest(InjectionRequest<?> injectionRequest) {
    checkNotCompacted();
    if (injectionRequests == null) {
      injectionRequests = Sets.newLinkedHashSet();
    }
    injectionRequests.add(injectionRequest);
  }

  public Set<InjectionRequest<?>> getInjectionRequestsThisLevel() {
    return injectionRequests == null ? ImmutableSet.of() : injectionRequests;
  }

  public void putMembersInjectorLookup(MembersInjectorLookup<?> membersInjectorLookup) {
    checkNotCompacted();
    if (membersInjectorLookups == null) {
      membersInjectorLookups = Sets.newLinkedHashSet();
    }
    membersInjectorLookups.add(membersInjectorLookup);
  }

  public Set<MembersInjectorLookup<?>> getMembersInjectorLookupsThisLevel() {
    return membersInjectorLookups == null ? ImmutableSet.of() : membersInjectorLookups;
  }

  public ScopeBinding getScopeBinding(Class<? extends Annotation> annotationType) {
    ScopeBinding scopeBinding = scopes == null ? null : scopes.get(annotationType);
    if (scopeBinding == null && parent != null) {
      return parent.getScopeBinding(annotationType);
    } else {
      return scopeBinding;
    }
  }

  public void putScopeBinding(Class<? extends Annotation> annotationType, ScopeBinding scope) {
    checkNotCompacted();
    if (scopes == null) {
      scopes = Maps.newHashMap();
    }
    scopes.put(annotationType, scope);
  }

  public Collection<ScopeBinding> getScopeBindingsThisLevel() {
    return scopes == null ? ImmutableList.of() : scopes.values();
  }

  public Iterable<TypeConverterBinding> getConvertersThisLevel() {
    return converters == null ? ImmutableList.of() : converters;
  }

  public void addConverter(TypeConverterBinding typeConverterBinding) {
    checkNotCompacted();
    if (converters == null) {
      converters = Lists.newArrayList();
    }
    converters.add(typeConverterBinding);
  }

  public TypeConverterBinding getConverter(
      String stringValue, TypeLiteral<?> type, Errors errors, Object source) {
    TypeConverterBinding matchingConverter = null;
    InjectorBindingData b = this;
    while (b != null) {
      List<TypeConverterBinding> levelConverters = b.converters;
      if (levelConverters != null) {
        for (int i = 0, size = levelConverters.size(); i < size; i++) {
          TypeConverterBinding converter = levelConverters.get(i);
          if (converter.getTypeMatcher().matches(type)) {
            if (matchingConverter != null) {
              errors.ambiguousTypeConversion(
                  stringValue, source, type, matchingConverter, converter);
            }
            matchingConverter = converter;
          }
        }
      }
      b = b.parent;
    }
    return matchingConverter;
  }

  public void addInterceptorBinding(InterceptorBinding interceptorBinding) {
    checkNotCompacted();
    if (interceptorBindings == null) {
      interceptorBindings = Lists.newArrayList();
    }
    interceptorBindings.add(interceptorBinding);
    cachedInterceptorBindings = null;
  }

  public ImmutableList<InterceptorBinding> getInterceptorBindings() {
    ImmutableList<InterceptorBinding> cached = cachedInterceptorBindings;
    if (cached != null) {
      return cached;
    } else {
      ImmutableList<InterceptorBinding> result =
          concatWithParent(
              parent != null ? parent.getInterceptorBindings() : null, interceptorBindings);
      cachedInterceptorBindings = result;
      return result;
    }
  }

  public ImmutableList<InterceptorBinding> getInterceptorBindingsThisLevel() {
    return interceptorBindings == null
        ? ImmutableList.of()
        : ImmutableList.copyOf(interceptorBindings);
  }

  public void addTypeListener(TypeListenerBinding listenerBinding) {
    checkNotCompacted();
    if (typeListenerBindings == null) {
      typeListenerBindings = Lists.newArrayList();
    }
    typeListenerBindings.add(listenerBinding);
  }

  public ImmutableList<TypeListenerBinding> getTypeListenerBindings() {
    return concatWithParent(
        parent != null ? parent.getTypeListenerBindings() : null, typeListenerBindings);
  }

  public ImmutableList<TypeListenerBinding> getTypeListenerBindingsThisLevel() {
    return typeListenerBindings == null
        ? ImmutableList.of()
        : ImmutableList.copyOf(typeListenerBindings);
  }

  public void addProvisionListener(ProvisionListenerBinding listenerBinding) {
    checkNotCompacted();
    if (provisionListenerBindings == null) {
      provisionListenerBindings = Lists.newArrayList();
    }
    provisionListenerBindings.add(listenerBinding);
  }

  public ImmutableList<ProvisionListenerBinding> getProvisionListenerBindings() {
    return concatWithParent(
        parent != null ? parent.getProvisionListenerBindings() : null, provisionListenerBindings);
  }

  public ImmutableList<ProvisionListenerBinding> getProvisionListenerBindingsThisLevel() {
    return provisionListenerBindings == null
        ? ImmutableList.of()
        : ImmutableList.copyOf(provisionListenerBindings);
  }

  public void addScanner(ModuleAnnotatedMethodScannerBinding scanner) {
    checkNotCompacted();
    if (scannerBindings == null) {
      scannerBindings = Lists.newArrayList();
    }
    scannerBindings.add(scanner);
  }

  public ImmutableList<ModuleAnnotatedMethodScannerBinding> getScannerBindings() {
    return concatWithParent(parent != null ? parent.getScannerBindings() : null, scannerBindings);
  }

  public ImmutableList<ModuleAnnotatedMethodScannerBinding> getScannerBindingsThisLevel() {
    return scannerBindings == null ? ImmutableList.of() : ImmutableList.copyOf(scannerBindings);
  }

  /**
   * Returns an immutable list combining {@code parentBindings} (if present) with {@code local},
   * avoiding copying when either side is empty.
   */
  private static <E> ImmutableList<E> concatWithParent(
      @Nullable ImmutableList<E> parentBindings, @Nullable List<E> local) {
    if (parentBindings == null || parentBindings.isEmpty()) {
      return local == null ? ImmutableList.of() : ImmutableList.copyOf(local);
    } else if (local == null || local.isEmpty()) {
      return parentBindings;
    } else {
      return ImmutableList.<E>builderWithExpectedSize(parentBindings.size() + local.size())
          .addAll(parentBindings)
          .addAll(local)
          .build();
    }
  }

  public Map<Class<? extends Annotation>, Scope> getScopes() {
    if (scopes == null || scopes.isEmpty()) {
      return ImmutableMap.of();
    } else {
      ImmutableMap.Builder<Class<? extends Annotation>, Scope> builder =
          ImmutableMap.builderWithExpectedSize(scopes.size());
      for (Map.Entry<Class<? extends Annotation>, ScopeBinding> entry : scopes.entrySet()) {
        builder.put(entry.getKey(), entry.getValue().getScope());
      }
      return builder.buildOrThrow();
    }
  }

  /**
   * Compacts mutable {@code HashMap}, {@code LinkedHashMap}, {@code LinkedHashSet}, and {@code
   * ArrayList} backing structures into compact immutable collections once static injector
   * initialization finishes (before dynamic injection exposes the injector to user code).
   */
  void compactAfterBuild() {
    checkNotCompacted();
    if (scopes != null) {
      scopes = ImmutableMap.copyOf(scopes);
    }
    if (providerLookups != null) {
      providerLookups = ImmutableSet.copyOf(providerLookups);
    }
    if (staticInjectionRequests != null) {
      staticInjectionRequests = ImmutableSet.copyOf(staticInjectionRequests);
    }
    if (membersInjectorLookups != null) {
      membersInjectorLookups = ImmutableSet.copyOf(membersInjectorLookups);
    }
    if (injectionRequests != null) {
      injectionRequests = ImmutableSet.copyOf(injectionRequests);
    }
    if (converters != null) {
      converters = ImmutableList.copyOf(converters);
    }
    if (interceptorBindings != null) {
      interceptorBindings =
          (parent == null && cachedInterceptorBindings != null)
              ? cachedInterceptorBindings
              : ImmutableList.copyOf(interceptorBindings);
    }
    if (typeListenerBindings != null) {
      typeListenerBindings = ImmutableList.copyOf(typeListenerBindings);
    }
    if (provisionListenerBindings != null) {
      provisionListenerBindings = ImmutableList.copyOf(provisionListenerBindings);
    }
    if (scannerBindings != null) {
      scannerBindings = ImmutableList.copyOf(scannerBindings);
    }
    compacted = true;
    Map<Key<?>, Binding<?>> mutable = explicitBindingsMutable;
    Map<Key<?>, Binding<?>> published =
        mutable != null ? ImmutableMap.copyOf(mutable) : explicitBindings;
    explicitBindingsMutable = null;
    // Volatile store publishes compacted explicitBindings for lock-free lookups and establishes a
    // happens-before edge for threads that read explicitBindings before accessing the compacted
    // non-volatile fields above; other readers rely on safe publication of the Injector or
    // synchronization on shellBuilder.lock().
    explicitBindings = published;
  }

  /**
   * Releases the temporary explicit-binding type index once {@link InternalInjectorCreator#build()}
   * completes so steady-state injectors retain zero secondary index overhead.
   */
  synchronized void finishBuild() {
    buildCompleted = true;
    indexedExplicitBindings = null;
  }

  /**
   * Returns an unmodifiable list of explicit bindings at this injector level matching {@code type},
   * preserving declaration order.
   */
  public ImmutableList<Binding<?>> getIndexedExplicitBindings(TypeLiteral<?> type) {
    if (!buildCompleted) {
      ImmutableList<Binding<?>> indexed = getIndexedExplicitBindingsDuringBuild(type);
      if (indexed != null) {
        return indexed;
      }
    }
    return findBindingsByTypeLinear(type);
  }

  @Nullable
  private synchronized ImmutableList<Binding<?>> getIndexedExplicitBindingsDuringBuild(
      TypeLiteral<?> type) {
    if (buildCompleted) {
      return null;
    }
    ListMultimap<TypeLiteral<?>, Binding<?>> index = indexedExplicitBindings;
    if (index == null) {
      Collection<Binding<?>> values = getExplicitBindingsThisLevel().values();
      index = ArrayListMultimap.create();
      for (Binding<?> binding : values) {
        index.put(binding.getKey().getTypeLiteral(), binding);
      }
      indexedExplicitBindings = index;
    }
    List<Binding<?>> matches = index.get(type);
    return matches.isEmpty() ? ImmutableList.of() : ImmutableList.copyOf(matches);
  }

  private ImmutableList<Binding<?>> findBindingsByTypeLinear(TypeLiteral<?> type) {
    Binding<?> firstMatch = null;
    ImmutableList.Builder<Binding<?>> builder = null;
    for (Binding<?> binding : getExplicitBindingsThisLevel().values()) {
      if (binding.getKey().getTypeLiteral().equals(type)) {
        if (firstMatch == null) {
          firstMatch = binding;
        } else {
          if (builder == null) {
            builder = ImmutableList.builder();
            builder.add(firstMatch);
          }
          builder.add(binding);
        }
      }
    }
    if (builder != null) {
      return builder.build();
    } else if (firstMatch != null) {
      return ImmutableList.of(firstMatch);
    } else {
      return ImmutableList.of();
    }
  }
}
