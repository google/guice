package com.google.inject.internal;

import static com.google.inject.internal.Element.Type.MAPBINDER;
import static com.google.inject.internal.Errors.checkConfiguration;
import static com.google.inject.internal.Errors.checkNotNull;
import static com.google.inject.internal.InternalMethodHandles.buildImmutableMapFactory;
import static com.google.inject.internal.RealMultibinder.setOf;
import static com.google.inject.util.Types.newParameterizedType;
import static com.google.inject.util.Types.newParameterizedTypeWithOwner;
import static java.lang.invoke.MethodType.methodType;

import com.google.common.base.Objects;
import com.google.common.base.Preconditions;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;
import com.google.errorprone.annotations.Keep;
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
import com.google.inject.multibindings.MapBinderBinding;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.multibindings.MultibindingsTargetVisitor;
import com.google.inject.spi.BindingTargetVisitor;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.ProviderInstanceBinding;
import com.google.inject.spi.ProviderWithExtensionVisitor;
import com.google.inject.util.Types;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The actual mapbinder plays several roles:
 *
 * <p>As a MapBinder, it acts as a factory for LinkedBindingBuilders for each of the map's values.
 * It delegates to a {@link Multibinder} of entries (keys to value providers).
 *
 * <p>As a Module, it installs the binding to the map itself, as well as to a corresponding map
 * whose values are providers.
 *
 * <p>As a module, this implements equals() and hashcode() in order to trick Guice into executing
 * its configure() method only once. That makes it so that multiple mapbinders can be created for
 * the same target map, but only one is bound. Since the list of bindings is retrieved from the
 * injector itself (and not the mapbinder), each mapbinder has access to all contributions from all
 * equivalent mapbinders.
 *
 * <p>Rather than binding a single Map.Entry&lt;K, V&gt;, the map binder binds keys and values
 * independently. This allows the values to be properly scoped.
 */
public final class RealMapBinder<K, V> implements Module {

  /**
   * Returns a new mapbinder that collects entries of {@code keyType}/{@code valueType} in a {@link
   * Map} that is itself bound with no binding annotation.
   */
  public static <K, V> RealMapBinder<K, V> newMapRealBinder(
      Binder binder, TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return newRealMapBinder(
        binder,
        keyType,
        valueType,
        Key.get(mapOf(keyType, valueType)),
        RealMultibinder.newRealSetBinder(binder, Key.get(entryOfProviderOf(keyType, valueType))));
  }

  /**
   * Returns a new mapbinder that collects entries of {@code keyType}/{@code valueType} in a {@link
   * Map} that is itself bound with {@code annotation}.
   */
  public static <K, V> RealMapBinder<K, V> newRealMapBinder(
      Binder binder, TypeLiteral<K> keyType, TypeLiteral<V> valueType, Annotation annotation) {
    return newRealMapBinder(
        binder,
        keyType,
        valueType,
        Key.get(mapOf(keyType, valueType), annotation),
        RealMultibinder.newRealSetBinder(
            binder, Key.get(entryOfProviderOf(keyType, valueType), annotation)));
  }

  /**
   * Returns a new mapbinder that collects entries of {@code keyType}/{@code valueType} in a {@link
   * Map} that is itself bound with {@code annotationType}.
   */
  public static <K, V> RealMapBinder<K, V> newRealMapBinder(
      Binder binder,
      TypeLiteral<K> keyType,
      TypeLiteral<V> valueType,
      Class<? extends Annotation> annotationType) {
    return newRealMapBinder(
        binder,
        keyType,
        valueType,
        Key.get(mapOf(keyType, valueType), annotationType),
        RealMultibinder.newRealSetBinder(
            binder, Key.get(entryOfProviderOf(keyType, valueType), annotationType)));
  }

  @SuppressWarnings("unchecked") // a map of <K, V> is safely a Map<K, V>
  static <K, V> TypeLiteral<Map<K, V>> mapOf(TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, V>>)
        TypeLiteral.get(Types.mapOf(keyType.getType(), valueType.getType()));
  }

  @SuppressWarnings("unchecked") // a provider map <K, V> is safely a Map<K, Provider<V>>
  static <K, V> TypeLiteral<Map<K, Provider<V>>> mapOfProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, Provider<V>>>)
        TypeLiteral.get(Types.mapOf(keyType.getType(), Types.providerOf(valueType.getType())));
  }

  // provider map <K, V> is safely a Map<K, jakarta.inject.Provider<V>>>
  @SuppressWarnings("unchecked")
  static <K, V> TypeLiteral<Map<K, jakarta.inject.Provider<V>>> mapOfJakartaProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, jakarta.inject.Provider<V>>>)
        TypeLiteral.get(
            Types.mapOf(
                keyType.getType(),
                newParameterizedType(jakarta.inject.Provider.class, valueType.getType())));
  }

  @SuppressWarnings("unchecked") // a provider map <K, Set<V>> is safely a Map<K, Set<Provider<V>>>
  static <K, V> TypeLiteral<Map<K, Set<Provider<V>>>> mapOfSetOfProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, Set<Provider<V>>>>)
        TypeLiteral.get(
            Types.mapOf(keyType.getType(), Types.setOf(Types.providerOf(valueType.getType()))));
  }

  @SuppressWarnings("unchecked") // a provider map <K, Set<V>> is safely a Map<K, Set<Provider<V>>>
  static <K, V> TypeLiteral<Map<K, Set<jakarta.inject.Provider<V>>>> mapOfSetOfJakartaProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, Set<jakarta.inject.Provider<V>>>>)
        TypeLiteral.get(
            Types.mapOf(
                keyType.getType(), Types.setOf(Types.jakartaProviderOf(valueType.getType()))));
  }

  @SuppressWarnings("unchecked") // a provider map <K, Set<V>> is safely a Map<K, Set<Provider<V>>>
  static <K, V> TypeLiteral<Map<K, Collection<Provider<V>>>> mapOfCollectionOfProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, Collection<Provider<V>>>>)
        TypeLiteral.get(
            Types.mapOf(
                keyType.getType(), Types.collectionOf(Types.providerOf(valueType.getType()))));
  }

  @SuppressWarnings("unchecked") // a provider map <K, Set<V>> is safely a Map<K, Set<Provider<V>>>
  static <K, V>
      TypeLiteral<Map<K, Collection<jakarta.inject.Provider<V>>>>
          mapOfCollectionOfJakartaProviderOf(TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map<K, Collection<jakarta.inject.Provider<V>>>>)
        TypeLiteral.get(
            Types.mapOf(
                keyType.getType(),
                Types.collectionOf(Types.jakartaProviderOf(valueType.getType()))));
  }

  @SuppressWarnings("unchecked") // a provider entry <K, V> is safely a Map.Entry<K, Provider<V>>
  static <K, V> TypeLiteral<Map.Entry<K, Provider<V>>> entryOfProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map.Entry<K, Provider<V>>>)
        TypeLiteral.get(
            newParameterizedTypeWithOwner(
                Map.class,
                Map.Entry.class,
                keyType.getType(),
                Types.providerOf(valueType.getType())));
  }

  @SuppressWarnings("unchecked") // a provider entry <K, V> is safely a Map.Entry<K, Provider<V>>
  static <K, V> TypeLiteral<Map.Entry<K, Provider<V>>> entryOfJakartaProviderOf(
      TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Map.Entry<K, Provider<V>>>)
        TypeLiteral.get(
            newParameterizedTypeWithOwner(
                Map.class,
                Map.Entry.class,
                keyType.getType(),
                Types.jakartaProviderOf(valueType.getType())));
  }

  @SuppressWarnings("unchecked") // a provider entry <K, V> is safely a Map.Entry<K, Provider<V>>
  static <K, V>
      TypeLiteral<Set<Map.Entry<K, jakarta.inject.Provider<V>>>> setOfEntryOfJakartaProviderOf(
          TypeLiteral<K> keyType, TypeLiteral<V> valueType) {
    return (TypeLiteral<Set<Map.Entry<K, jakarta.inject.Provider<V>>>>)
        TypeLiteral.get(Types.setOf(entryOfJakartaProviderOf(keyType, valueType).getType()));
  }

  /** Builds the SPI dependency set for single-value map providers. */
  private static <V> ImmutableSet<Dependency<?>> buildDependencies(
      Collection<Binding<V>> bindings, boolean asProviders) {
    ImmutableSet.Builder<Dependency<?>> builder =
        ImmutableSet.builderWithExpectedSize(bindings.size());
    for (Binding<V> binding : bindings) {
      Key<?> key = asProviders ? getKeyOfProvider(binding.getKey()) : binding.getKey();
      builder.add(Dependency.get(key));
    }
    return builder.build();
  }

  /** Builds the SPI dependency set for multimap providers. */
  private static <K, V> ImmutableSet<Dependency<?>> buildMultimapDependencies(
      Map<K, Set<Binding<V>>> multimapBindings, boolean asProviders) {
    ImmutableSet.Builder<Dependency<?>> builder = ImmutableSet.builder();
    for (Set<Binding<V>> bindings : multimapBindings.values()) {
      for (Binding<V> binding : bindings) {
        Key<?> key = asProviders ? getKeyOfProvider(binding.getKey()) : binding.getKey();
        builder.add(Dependency.get(key));
      }
    }
    return builder.build();
  }

  /** Given a {@code Key<T>} will return a {@code Key<Provider<T>>}. */
  @SuppressWarnings("unchecked")
  private static <T> Key<Provider<T>> getKeyOfProvider(Key<T> valueKey) {
    return (Key<Provider<T>>)
        valueKey.ofType(Types.providerOf(valueKey.getTypeLiteral().getType()));
  }

  // Note: We use valueTypeAndAnnotation effectively as a {@code Pair<TypeLiteral,
  // Annotation|Class>} since it's an easy way to group a type and an optional annotation type or
  // instance.
  static <K, V> RealMapBinder<K, V> newRealMapBinder(
      Binder binder, TypeLiteral<K> keyType, Key<V> valueTypeAndAnnotation) {
    TypeLiteral<V> valueType = valueTypeAndAnnotation.getTypeLiteral();
    return newRealMapBinder(
        binder,
        keyType,
        valueType,
        valueTypeAndAnnotation.ofType(mapOf(keyType, valueType)),
        RealMultibinder.newRealSetBinder(
            binder, valueTypeAndAnnotation.ofType(entryOfProviderOf(keyType, valueType))));
  }

  private static <K, V> RealMapBinder<K, V> newRealMapBinder(
      Binder binder,
      TypeLiteral<K> keyType,
      TypeLiteral<V> valueType,
      Key<Map<K, V>> mapKey,
      RealMultibinder<Map.Entry<K, Provider<V>>> entrySetBinder) {
    RealMapBinder<K, V> mapBinder =
        new RealMapBinder<>(binder, keyType, valueType, mapKey, entrySetBinder);
    binder.install(mapBinder);
    return mapBinder;
  }

  // Until the injector initializes us, we don't know what our dependencies are,
  // so initialize to the whole Injector.
  private static final ImmutableSet<Dependency<?>> MODULE_DEPENDENCIES =
      ImmutableSet.<Dependency<?>>of(Dependency.get(Key.get(Injector.class)));

  private final BindingSelection<K, V> bindingSelection;
  private final Binder binder;

  private final RealMultibinder<Map.Entry<K, Provider<V>>> entrySetBinder;

  private RealMapBinder(
      Binder binder,
      TypeLiteral<K> keyType,
      TypeLiteral<V> valueType,
      Key<Map<K, V>> mapKey,
      RealMultibinder<Map.Entry<K, Provider<V>>> entrySetBinder) {
    this.bindingSelection =
        new BindingSelection<>(keyType, valueType, mapKey, entrySetBinder.getBindingSelection());
    this.binder = binder;
    this.entrySetBinder = entrySetBinder;
  }

  public void permitDuplicates() {
    checkConfiguration(!bindingSelection.isInitialized(), "MapBinder was already initialized");
    entrySetBinder.permitDuplicates();
    binder.install(new MultimapBinder<K, V>(bindingSelection));
  }

  /** Adds a binding to the map for the given key. */
  Key<V> getKeyForNewValue(K key) {
    checkNotNull(key, "key");
    checkConfiguration(!bindingSelection.isInitialized(), "MapBinder was already initialized");

    Key<V> valueKey =
        Key.get(
            bindingSelection.getValueType(),
            new RealElement(
                bindingSelection.getEntrySetSelection().getSetName(),
                MAPBINDER,
                bindingSelection.getKeyType().toString()));
    entrySetBinder.addBinding().toProvider(new ProviderMapEntry<K, V>(key, valueKey));
    return valueKey;
  }

  /**
   * This creates two bindings. One for the {@code Map.Entry<K, Provider<V>>} and another for {@code
   * V}.
   */
  public LinkedBindingBuilder<V> addBinding(K key) {
    return binder.bind(getKeyForNewValue(key));
  }

  @SuppressWarnings({"unchecked", "rawtypes"}) // we use raw Key to link bindings.
  @Override
  public void configure(Binder binder) {
    checkConfiguration(!bindingSelection.isInitialized(), "MapBinder was already initialized");

    // Binds a Map<K, Provider<V>>
    Key<Map<K, Provider<V>>> providerMapKey = bindingSelection.getProviderMapKey();
    binder.bind(providerMapKey).toProvider(new RealProviderMapProvider<>(bindingSelection));

    // The map this exposes is internally an ImmutableMap, so it's OK to massage
    // the guice Provider to jakarta Provider in the value (since Guice provider
    // implements jakarta Provider).
    binder.bind(bindingSelection.getJakartaProviderMapKey()).to((Key) providerMapKey);

    // Bind Map<K, V> to the provider w/ extension support.
    binder
        .bind(bindingSelection.getMapKey())
        .toProvider(new ExtensionRealMapProvider<>(bindingSelection));
    // Bind Map<K, ? extends V> to the provider w/o the extension support.
    binder
        .bind(bindingSelection.getMapOfKeyExtendsValueKey())
        .to((Key) bindingSelection.getMapKey());

    // The Map.Entries are all ProviderMapEntry instances which do not allow setValue, so it is
    // safe to massage the return type like this
    binder
        .bind(bindingSelection.getEntrySetJakartaProviderKey())
        .to((Key) bindingSelection.getEntrySetSelection().getSetKey());
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof RealMapBinder
        && ((RealMapBinder<?, ?>) o).bindingSelection.equals(bindingSelection);
  }

  @Override
  public int hashCode() {
    return bindingSelection.hashCode();
  }

  /**
   * The BindingSelection contains some of the core state and logic for the MapBinder.
   *
   * <p>It computes keys for the various Map permutations on demand rather than retaining them on
   * the injector. It also builds up maps from {@code K} to {@code Binding<V>}, which is used by all
   * of the internal factories to actually provide the desired maps.
   *
   * <p>During initialization time there is only one BindingSelection. It is possible that multiple
   * different BindingSelections are constructed. Specifically, in the case of two different modules
   * each adding bindings to the same MapBinder. If that happens, we define the BindingSelection
   * held by the {@link ExtensionRealMapProvider} to be the authoritative one. The logic for this
   * exists in {@link RealMultimapBinderProviderWithDependencies}. This is done to avoid confusion
   * because the BindingSelection contains mutable state.
   */
  private static final class BindingSelection<K, V> {
    private enum InitializationState {
      UNINITIALIZED,
      INITIALIZED,
      HAS_ERRORS;
    }

    private final TypeLiteral<K> keyType;
    private final TypeLiteral<V> valueType;
    private final Key<Map<K, V>> mapKey;

    // Hold only the entry-set Multibinder's BindingSelection (not RealMultibinder) so long-lived
    // injector providers cannot retain the configuration-time Binder.
    private final RealMultibinder.BindingSelection<Map.Entry<K, Provider<V>>> entrySetSelection;

    private InitializationState initializationState;

    /**
     * These are built during initialization and used by all factories to actually provide the
     * relevant maps. These contain all of the necessary information about the map binder.
     */
    private ImmutableMap<K, Binding<V>> mapBindings;

    private ImmutableMap<K, Set<Binding<V>>> multimapBindings;
    private ImmutableList<Map.Entry<K, Binding<V>>> entries;

    /**
     * Indicates if this Map permits duplicates. It is initialized during initialization by querying
     * the injector. This is done because multiple different modules can contribute to a MapBinder,
     * and any one could set permitDuplicates.
     */
    private boolean permitsDuplicates;

    private BindingSelection(
        TypeLiteral<K> keyType,
        TypeLiteral<V> valueType,
        Key<Map<K, V>> mapKey,
        RealMultibinder.BindingSelection<Map.Entry<K, Provider<V>>> entrySetSelection) {
      this.keyType = keyType;
      this.valueType = valueType;
      this.mapKey = mapKey;
      this.entrySetSelection = entrySetSelection;
      this.initializationState = InitializationState.UNINITIALIZED;
    }

    /**
     * Will initialize internal data structures.
     *
     * @return {@code true} if initialization was successful, {@code false} if there were errors
     */
    private boolean tryInitialize(InjectorImpl injector, Errors errors) {
      // Every one of our providers will call this method, so only execute the logic once.
      if (initializationState != InitializationState.UNINITIALIZED) {
        return initializationState != InitializationState.HAS_ERRORS;
      }

      // Multiple different modules can all contribute to the same MapBinder, and if any
      // one of them permits duplicates, then the map binder as a whole will permit duplicates.
      // Since permitDuplicates() may not have been called on this instance, we need to go
      // to the injector to see if permitDuplicates was set.
      permitsDuplicates = entrySetSelection.permitsDuplicates(injector);

      // We now build the Map<K, Set<Binding<V>>> from the entry-set Multibinder's
      // BindingSelection. It exposes all of the ProviderMapEntrys, and once we have those, it's
      // easy to iterate through them to organize them by K.
      Map<K, ImmutableSet.Builder<Binding<V>>> bindingMultimapMutable = new LinkedHashMap<>();
      Map<K, Binding<V>> bindingMapMutable = new LinkedHashMap<>();
      SetMultimap<K, Indexer.IndexedBinding> index = HashMultimap.create();
      Indexer indexer = new Indexer(injector);
      Multimap<K, Binding<V>> duplicates = null;

      ImmutableList.Builder<Map.Entry<K, Binding<V>>> entriesBuilder = ImmutableList.builder();

      // We get all of the Bindings that were put into the entry-set Multibinder.
      for (Binding<Map.Entry<K, Provider<V>>> binding :
          injector.findBindingsByType(entrySetSelection.getElementTypeLiteral())) {
        if (entrySetSelection.containsElement(binding)) {

          // Protected by findBindingByType() and the fact that all providers are added by us
          // in addBinding(). It would theoretically be possible for someone to directly
          // add their own binding to the entrySetBinder, but they shouldn't do that.
          @SuppressWarnings({"unchecked", "rawtypes"})
          ProviderInstanceBinding<ProviderMapEntry<K, V>> entryBinding =
              (ProviderInstanceBinding) binding;

          // We added all these bindings initially, so we know they are ProviderMapEntrys
          @SuppressWarnings({"unchecked", "rawtypes"})
          ProviderMapEntry<K, V> entry = (ProviderMapEntry) entryBinding.getUserSuppliedProvider();
          K key = entry.getKey();

          Key<V> valueKey = entry.getValueKey();
          Binding<V> valueBinding = injector.getExistingBinding(valueKey);

          // Use the indexer to de-dupe user bindings. This is needed because of the
          // uniqueId in RealElement. The uniqueId intentionally circumvents the regular
          // Guice deduplication, so we need to re-implement our own here, ignoring
          // uniqueId.
          if (index.put(key, valueBinding.acceptTargetVisitor(indexer))) {

            entriesBuilder.add(Maps.immutableEntry(key, valueBinding));

            Binding<V> previous = bindingMapMutable.put(key, valueBinding);
            // Check if this is a duplicate binding
            if (previous != null && !permitsDuplicates) {
              if (duplicates == null) {
                // This is linked for both keys and values to maintain order
                duplicates = LinkedHashMultimap.create();
              }

              // We add both the previous and the current value to the duplicates map.
              // This is because if there are three duplicates, we will only execute this code
              // for the second and third, but we want all three values to display a helpful
              // error message. We rely on the multimap to dedupe repeated values.
              duplicates.put(key, previous);
              duplicates.put(key, valueBinding);
            }

            // Don't do extra work unless we need to
            if (permitsDuplicates) {
              // Add the binding, creating a set builder if it's the first time we've seen it
              bindingMultimapMutable
                  .computeIfAbsent(key, k -> ImmutableSet.builder())
                  .add(valueBinding);
            }
          }
        }
      }

      // It is safe to check if duplicates is non-null because if duplicates are allowed,
      // we don't build up this data structure
      if (duplicates != null) {
        initializationState = InitializationState.HAS_ERRORS;
        reportDuplicateKeysError(mapKey, duplicates, errors);

        return false;
      }

      // Build all of the ImmutableSet.Builders,
      // transforming from Map<K, ImmutableSet.Builder<Binding<V>>> to
      // ImmutableMap<K, Set<Binding<V>>>
      ImmutableMap.Builder<K, Set<Binding<V>>> bindingsMultimapBuilder = ImmutableMap.builder();
      for (Map.Entry<K, ImmutableSet.Builder<Binding<V>>> entry :
          bindingMultimapMutable.entrySet()) {
        bindingsMultimapBuilder.put(entry.getKey(), entry.getValue().build());
      }
      mapBindings = ImmutableMap.copyOf(bindingMapMutable);
      multimapBindings = bindingsMultimapBuilder.buildOrThrow();

      entries = entriesBuilder.build();

      initializationState = InitializationState.INITIALIZED;

      return true;
    }

    private static <K, V> void reportDuplicateKeysError(
        Key<Map<K, V>> mapKey, Multimap<K, Binding<V>> duplicates, Errors errors) {
      errors.duplicateMapKey(mapKey, duplicates);
      return;
    }

    private boolean containsElement(Element element) {
      if (entrySetSelection.containsElement(element)) {
        return true;
      } else if (!(element instanceof Binding)) {
        return false; // cannot match
      }

      Key<?> key = ((Binding<?>) element).getKey();
      if (matchesValueKey(key)) {
        return true;
      } else if (key.getAnnotationType() != mapKey.getAnnotationType()) {
        return false;
      }

      // Guard auxiliary-key construction by raw type so misses allocate zero Keys.
      Class<?> rawType = key.getTypeLiteral().getRawType();
      if (rawType == Map.class) {
        return key.equals(mapKey)
            || key.equals(getProviderMapKey())
            || key.equals(getJakartaProviderMapKey())
            || key.equals(getMultimapKey())
            || key.equals(getProviderSetMultimapKey())
            || key.equals(getJakartaProviderSetMultimapKey())
            || key.equals(getProviderCollectionMultimapKey())
            || key.equals(getJakartaProviderCollectionMultimapKey())
            || key.equals(getMapOfKeyExtendsValueKey());
      } else if (rawType == Set.class) {
        return
            key.equals(getEntrySetJakartaProviderKey());
      } else {
        return false;
      }
    }

    /** Returns true if the key indicates this is a value in the map. */
    private boolean matchesValueKey(Key<?> key) {
      return key.getAnnotation() instanceof RealElement
          && ((RealElement) key.getAnnotation()).setName().equals(entrySetSelection.getSetName())
          && ((RealElement) key.getAnnotation()).type() == MAPBINDER
          && ((RealElement) key.getAnnotation()).keyType().equals(keyType.toString())
          && key.getTypeLiteral().equals(valueType);
    }

    private Key<Map<K, Provider<V>>> getProviderMapKey() {
      return mapKey.ofType(mapOfProviderOf(keyType, valueType));
    }

    private Key<Map<K, jakarta.inject.Provider<V>>> getJakartaProviderMapKey() {
      return mapKey.ofType(mapOfJakartaProviderOf(keyType, valueType));
    }

    private Key<Map<K, Set<V>>> getMultimapKey() {
      return mapKey.ofType(mapOf(keyType, setOf(valueType)));
    }

    private Key<Map<K, Set<Provider<V>>>> getProviderSetMultimapKey() {
      return mapKey.ofType(mapOfSetOfProviderOf(keyType, valueType));
    }

    private Key<Map<K, Set<jakarta.inject.Provider<V>>>> getJakartaProviderSetMultimapKey() {
      return mapKey.ofType(mapOfSetOfJakartaProviderOf(keyType, valueType));
    }

    private Key<Map<K, Collection<Provider<V>>>> getProviderCollectionMultimapKey() {
      return mapKey.ofType(mapOfCollectionOfProviderOf(keyType, valueType));
    }

    private Key<Map<K, Collection<jakarta.inject.Provider<V>>>>
        getJakartaProviderCollectionMultimapKey() {
      return mapKey.ofType(mapOfCollectionOfJakartaProviderOf(keyType, valueType));
    }

    private Key<Set<Map.Entry<K, jakarta.inject.Provider<V>>>> getEntrySetJakartaProviderKey() {
      return mapKey.ofType(setOfEntryOfJakartaProviderOf(keyType, valueType));
    }

    @SuppressWarnings("unchecked")
    private Key<Map<K, ? extends V>> getMapOfKeyExtendsValueKey() {
      Type extendsValue = Types.subtypeOf(valueType.getType());
      Type mapOfKeyAndExtendsValue = Types.mapOf(keyType.getType(), extendsValue);
      return (Key<Map<K, ? extends V>>) mapKey.ofType(mapOfKeyAndExtendsValue);
    }

    private ImmutableMap<K, Binding<V>> getMapBindings() {
      checkConfiguration(isInitialized(), "MapBinder has not yet been initialized");
      return mapBindings;
    }

    private ImmutableMap<K, Set<Binding<V>>> getMultimapBindings() {
      checkConfiguration(isInitialized(), "MapBinder has not yet been initialized");
      return multimapBindings;
    }

    private ImmutableList<Map.Entry<K, Binding<V>>> getEntries() {
      checkConfiguration(isInitialized(), "MapBinder has not yet been initialized");
      return entries;
    }

    private boolean isInitialized() {
      return initializationState == InitializationState.INITIALIZED;
    }

    private TypeLiteral<K> getKeyType() {
      return keyType;
    }

    private TypeLiteral<V> getValueType() {
      return valueType;
    }

    private Key<Map<K, V>> getMapKey() {
      return mapKey;
    }

    private RealMultibinder.BindingSelection<Map.Entry<K, Provider<V>>> getEntrySetSelection() {
      return entrySetSelection;
    }

    private boolean permitsDuplicates() {
      if (isInitialized()) {
        return permitsDuplicates;
      } else {
        throw new UnsupportedOperationException(
            "permitsDuplicates() not supported for module bindings");
      }
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof BindingSelection && ((BindingSelection<?, ?>) o).mapKey.equals(mapKey);
    }

    @Override
    public int hashCode() {
      return mapKey.hashCode();
    }
  }

  private static final class RealProviderMapProvider<K, V>
      extends RealMapBinderProviderWithDependencies<K, V, Map<K, Provider<V>>> {
    private ImmutableMap<K, Provider<V>> mapOfProviders;

    private RealProviderMapProvider(BindingSelection<K, V> bindingSelection) {
      super(bindingSelection);
    }

    @Override
    public ImmutableSet<Dependency<?>> getDependencies() {
      return bindingSelection.isInitialized()
          ? buildDependencies(bindingSelection.getMapBindings().values(), /* asProviders= */ true)
          : RealMapBinder.MODULE_DEPENDENCIES;
    }

    @Override
    protected void doInitialize(InjectorImpl injector, Errors errors) {
      ImmutableMap<K, Binding<V>> mapBindings = bindingSelection.getMapBindings();
      ImmutableMap.Builder<K, Provider<V>> mapOfProvidersBuilder =
          ImmutableMap.builderWithExpectedSize(mapBindings.size());
      for (Map.Entry<K, Binding<V>> entry : mapBindings.entrySet()) {
        mapOfProvidersBuilder.put(entry.getKey(), entry.getValue().getProvider());
      }

      mapOfProviders = mapOfProvidersBuilder.buildOrThrow();
    }

    @Override
    protected Map<K, Provider<V>> doProvision(InternalContext context, Dependency<?> dependency) {
      return mapOfProviders;
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return provisionCallback == null && mapOfProviders != null;
    }

    @Nullable
    @Override
    Map<K, Provider<V>> peekCachedInvariantValue() {
      return provisionCallback == null ? mapOfProviders : null;
    }

    @Override
    Provider<Map<K, Provider<V>>> doMakeProvider(InjectorImpl injector, Object keyOrDependency) {
      return InternalFactory.makeProviderFor(mapOfProviders, this);
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      return InternalMethodHandles.constantFactoryGetHandle(mapOfProviders);
    }
  }

  /**
   * Implementation of a provider instance for the map that also exposes details about the MapBinder
   * using the extension SPI, delegating to another provider instance for non-extension (e.g, the
   * actual provider instance info) data.
   */
  private static final class ExtensionRealMapProvider<K, V>
      extends RealMapBinderProviderWithDependencies<K, V, Map<K, V>>
      implements ProviderWithExtensionVisitor<Map<K, V>>, MapBinderBinding<Map<K, V>> {
    /**
     * An array of all the injectors.
     *
     * <p>This is parallel to array of keys below
     */
    SingleParameterInjector<V>[] injectors;

    K[] keys;

    /**
     * Lazily cached {@link ImmutableMap} when every entry factory is invariant (constant or
     * {@code @Singleton}) and provisions cleanly without circular proxies, or {@link
     * InternalFactory#NOT_CACHEABLE} when at least one entry is non-invariant.
     */
    @LazyInit private volatile Object cachedMap;

    ExtensionRealMapProvider(BindingSelection<K, V> bindingSelection) {
      super(bindingSelection);
    }

    @SuppressWarnings("ReferenceEquality") // Sentinel identity check against NOT_CACHEABLE.
    private boolean isCacheable(int remainingHops) {
      if (!isInitialized()) {
        return false;
      }
      SingleParameterInjector<V>[] localInjectors = injectors;
      if (localInjectors == null) {
        return true;
      }
      Object cached = cachedMap;
      if (cached == InternalFactory.NOT_CACHEABLE) {
        return false;
      } else if (cached != null) {
        return true;
      } else if (remainingHops <= 0) {
        return false;
      } else if (InternalFactory.areAllInvariant(localInjectors, remainingHops - 1)) {
        return true;
      } else {
        if (remainingHops == InternalFactory.MAX_INVARIANT_DEPTH) {
          cachedMap = InternalFactory.NOT_CACHEABLE;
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
      "unchecked", // Non-sentinel cachedMap always holds ImmutableMap<K, V>.
    })
    Map<K, V> peekCachedInvariantValue() {
      if (!isInitialized() || provisionCallback != null) {
        return null;
      } else if (injectors == null) {
        return ImmutableMap.of();
      } else {
        Object cached = cachedMap;
        return (cached != null && cached != InternalFactory.NOT_CACHEABLE)
            ? (Map<K, V>) cached
            : null;
      }
    }

    @Override
    protected void doInitialize(InjectorImpl injector, Errors errors) throws ErrorsException {
      ImmutableMap<K, Binding<V>> mapBindings = bindingSelection.getMapBindings();
      @SuppressWarnings("unchecked")
      K[] keysArray = (K[]) new Object[mapBindings.size()];
      keys = keysArray;
      List<Dependency<?>> dependenciesList = new ArrayList<>(mapBindings.size());
      int i = 0;
      for (Map.Entry<K, Binding<V>> entry : mapBindings.entrySet()) {
        dependenciesList.add(Dependency.get(entry.getValue().getKey()));
        keys[i] = entry.getKey();
        i++;
      }

      // We know the type because we built up our own list of dependencies, it's just
      // that the interface uses a "?" generic
      @SuppressWarnings("unchecked")
      SingleParameterInjector<V>[] typedInjectors =
          (SingleParameterInjector<V>[]) injector.getParametersInjectors(dependenciesList, errors);
      injectors = typedInjectors;
    }

    @Override
    @SuppressWarnings("ReferenceEquality") // Sentinel identity check against NOT_CACHEABLE.
    protected Map<K, V> doProvision(InternalContext context, Dependency<?> dependency)
        throws InternalProvisionException {
      SingleParameterInjector<V>[] localInjectors = injectors;
      if (localInjectors == null) {
        // if injectors == null, then we have no bindings so return the empty map.
        return ImmutableMap.of();
      }

      Object cached = cachedMap;
      if (cached != null && cached != InternalFactory.NOT_CACHEABLE) {
        @SuppressWarnings("unchecked") // Non-sentinel cachedMap always holds ImmutableMap<K, V>.
        Map<K, V> cachedResult = (Map<K, V>) cached;
        return cachedResult;
      }

      boolean canCache = cached == null && isCacheable(InternalFactory.MAX_INVARIANT_DEPTH);

      K[] localKeys = keys;
      if (localInjectors.length == 1) {
        K key = localKeys[0];
        V value = localInjectors[0].inject(context);
        if (value == null) {
          throw createNullValueException(
              key, bindingSelection.getMapBindings().get(key).getSource());
        }
        ImmutableMap<K, V> result = ImmutableMap.of(key, value);
        if (canCache
            && InternalFactory.isPublishedInvariantValue(localInjectors[0].getFactory(), value)) {
          // Safe publication: ImmutableMap is immutable and published via volatile write.
          cachedMap = result;
        }
        return result;
      }

      ImmutableMap.Builder<K, V> resultBuilder =
          ImmutableMap.builderWithExpectedSize(localInjectors.length);
      boolean sawUncacheableValue = false;
      for (int i = 0; i < localInjectors.length; i++) {
        SingleParameterInjector<V> injector = localInjectors[i];
        K key = localKeys[i];

        V value = injector.inject(context);

        if (value == null) {
          throw createNullValueException(
              key, bindingSelection.getMapBindings().get(key).getSource());
        }
        if (canCache
            && !sawUncacheableValue
            && !InternalFactory.isPublishedInvariantValue(injector.getFactory(), value)) {
          sawUncacheableValue = true;
        }

        resultBuilder.put(key, value);
      }

      ImmutableMap<K, V> result = resultBuilder.buildOrThrow();
      if (canCache && !sawUncacheableValue) {
        // Safe publication: ImmutableMap is immutable and published via volatile write.
        cachedMap = result;
      }
      return result;
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      if (injectors == null) {
        return InternalMethodHandles.constantFactoryGetHandle(ImmutableMap.of());
      }
      List<Map.Entry<K, MethodHandle>> entries = new ArrayList<>(injectors.length);
      for (int i = 0; i < injectors.length; i++) {
        var key = keys[i];
        var valueHandle = injectors[i].getInjectHandle(context);

        // Null check the value.
        valueHandle =
            MethodHandles.filterReturnValue(
                valueHandle,
                MethodHandles.insertArguments(
                    MAYBE_THROW_NULL_VALUE_EXCEPTION_MH,
                    1,
                    key,
                    bindingSelection.getMapBindings().get(key).getSource()));
        entries.add(Map.entry(key, valueHandle));
      }
      return MethodHandles.dropArguments(buildImmutableMapFactory(entries), 1, Dependency.class);
    }

    @Override
    Provider<Map<K, V>> doMakeProvider(InjectorImpl injector, Object keyOrDependency) {
      if (injectors == null) {
        return InternalFactory.makeProviderFor(ImmutableMap.of(), this);
      } else if (isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)) {
        return InternalFactory.makeInvariantCachingProvider(this, injector, keyOrDependency);
      } else {
        return InternalFactory.makeDefaultProvider(this, injector, keyOrDependency);
      }
    }

    @Override
    public ImmutableSet<Dependency<?>> getDependencies() {
      return bindingSelection.isInitialized()
          ? buildDependencies(bindingSelection.getMapBindings().values(), /* asProviders= */ false)
          : RealMapBinder.MODULE_DEPENDENCIES;
    }

    BindingSelection<K, V> getBindingSelection() {
      return bindingSelection;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <B, W> W acceptExtensionVisitor(
        BindingTargetVisitor<B, W> visitor, ProviderInstanceBinding<? extends B> binding) {
      if (visitor instanceof MultibindingsTargetVisitor) {
        return ((MultibindingsTargetVisitor<Map<K, V>, W>) visitor).visit(this);
      } else {
        return visitor.visit(binding);
      }
    }

    @Override
    public Key<Map<K, V>> getMapKey() {
      return bindingSelection.getMapKey();
    }

    @Override
    public Set<Key<?>> getAlternateMapKeys() {
      return ImmutableSet.of(
          (Key<?>) bindingSelection.getJakartaProviderMapKey(),
          (Key<?>) bindingSelection.getProviderMapKey(),
          (Key<?>) bindingSelection.getProviderSetMultimapKey(),
          (Key<?>) bindingSelection.getJakartaProviderSetMultimapKey(),
          (Key<?>) bindingSelection.getProviderCollectionMultimapKey(),
          (Key<?>) bindingSelection.getJakartaProviderCollectionMultimapKey(),
          (Key<?>) bindingSelection.getMultimapKey(),
          (Key<?>) bindingSelection.getMapOfKeyExtendsValueKey());
    }

    @Override
    public TypeLiteral<K> getKeyTypeLiteral() {
      return bindingSelection.getKeyType();
    }

    @Override
    public TypeLiteral<V> getValueTypeLiteral() {
      return bindingSelection.getValueType();
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Map.Entry<?, Binding<?>>> getEntries() {
      if (bindingSelection.isInitialized()) {
        return (List<Map.Entry<?, Binding<?>>>) (List<?>) bindingSelection.getEntries();
      } else {
        throw new UnsupportedOperationException("getEntries() not supported for module bindings");
      }
    }

    @Override
    public List<Map.Entry<?, Binding<?>>> getEntries(Iterable<? extends Element> elements) {
      // Iterate over the elements, building up the below maps
      // This is a preprocessing step allowing us to only iterate over elements
      // once and have O(n) runtime
      ImmutableMultimap.Builder<K, Key<V>> keyToValueKeyBuilder = ImmutableMultimap.builder();
      ImmutableMap.Builder<Key<V>, Binding<V>> valueKeyToBindingBuilder = ImmutableMap.builder();
      ImmutableMap.Builder<Key<V>, K> valueKeyToKeyBuilder = ImmutableMap.builder();
      ImmutableMap.Builder<Key<V>, Binding<Map.Entry<K, Provider<V>>>>
          valueKeyToEntryBindingBuilder = ImmutableMap.builder();
      for (Element element : elements) {
        if (element instanceof Binding) {
          Binding<?> binding = (Binding<?>) element;
          if (bindingSelection.matchesValueKey(binding.getKey())
              && binding.getKey().getTypeLiteral().equals(bindingSelection.valueType)) {
            // Safe because of the check on the type literal above
            @SuppressWarnings("unchecked")
            Binding<V> typedBinding = (Binding<V>) binding;
            Key<V> typedKey = typedBinding.getKey();
            valueKeyToBindingBuilder.put(typedKey, typedBinding);
          }
        }

        if (element instanceof ProviderInstanceBinding
            && bindingSelection.getEntrySetSelection().containsElement(element)) {
          // Safe because of the instanceof check, and containsElement() check
          @SuppressWarnings({"unchecked", "rawtypes"})
          ProviderInstanceBinding<Map.Entry<K, Provider<V>>> entryBinding =
              (ProviderInstanceBinding) element;

          // Safe because of the check for containsElement() above
          @SuppressWarnings("unchecked")
          Provider<Map.Entry<K, Provider<V>>> typedProvider =
              (Provider<Map.Entry<K, Provider<V>>>) entryBinding.getUserSuppliedProvider();
          Provider<Map.Entry<K, Provider<V>>> userSuppliedProvider = typedProvider;

          if (userSuppliedProvider instanceof ProviderMapEntry) {
            // Safe because of the instanceof check
            ProviderMapEntry<K, V> typedUserSuppliedProvider =
                (ProviderMapEntry<K, V>) userSuppliedProvider;
            ProviderMapEntry<K, V> entry = typedUserSuppliedProvider;

            keyToValueKeyBuilder.put(entry.getKey(), entry.getValueKey());
            valueKeyToEntryBindingBuilder.put(entry.getValueKey(), entryBinding);
            valueKeyToKeyBuilder.put(entry.getValueKey(), entry.getKey());
          }
        }
      }

      ImmutableMultimap<K, Key<V>> keyToValueKey = keyToValueKeyBuilder.build();
      ImmutableMap<Key<V>, K> valueKeyToKey = valueKeyToKeyBuilder.buildOrThrow();
      ImmutableMap<Key<V>, Binding<V>> valueKeyToBinding = valueKeyToBindingBuilder.buildOrThrow();
      ImmutableMap<Key<V>, Binding<Map.Entry<K, Provider<V>>>> valueKeyToEntryBinding =
          valueKeyToEntryBindingBuilder.buildOrThrow();

      // Check that there is a 1:1 mapping from keys from the ProviderMapEntrys to the
      // keys from the Bindings.
      Set<Key<V>> keysFromProviderMapEntrys = Sets.newHashSet(keyToValueKey.values());
      Set<Key<V>> keysFromBindings = valueKeyToBinding.keySet();

      if (!keysFromProviderMapEntrys.equals(keysFromBindings)) {
        Set<Key<V>> keysOnlyFromProviderMapEntrys =
            Sets.difference(keysFromProviderMapEntrys, keysFromBindings);
        Set<Key<V>> keysOnlyFromBindings =
            Sets.difference(keysFromBindings, keysFromProviderMapEntrys);

        StringBuilder sb = new StringBuilder("Expected a 1:1 mapping from map keys to values.");

        if (!keysOnlyFromBindings.isEmpty()) {
          sb.append(
              Errors.format("\nFound these Bindings that were missing an associated entry:\n"));
          for (Key<V> key : keysOnlyFromBindings) {
            sb.append(
                Errors.format("  %s bound at: %s\n", key, valueKeyToBinding.get(key).getSource()));
          }
        }

        if (!keysOnlyFromProviderMapEntrys.isEmpty()) {
          sb.append(Errors.format("\nFound these map keys without a corresponding value:\n"));
          for (Key<V> key : keysOnlyFromProviderMapEntrys) {
            sb.append(
                Errors.format(
                    "  '%s' bound at: %s\n",
                    valueKeyToKey.get(key), valueKeyToEntryBinding.get(key).getSource()));
          }
        }

        throw new IllegalArgumentException(sb.toString());
      }

      // Now that we have the two maps, generate the result map
      ImmutableList.Builder<Map.Entry<?, Binding<?>>> resultBuilder = ImmutableList.builder();
      for (Map.Entry<K, Key<V>> entry : keyToValueKey.entries()) {
        Binding<?> binding = valueKeyToBinding.get(entry.getValue());
        // No null check for binding needed because of the above check to make sure all the
        // values in keyToValueKey are present as keys in valueKeyToBinding

        @SuppressWarnings({"unchecked", "rawtypes"})
        Map.Entry<?, Binding<?>> newEntry =
            (Map.Entry) Maps.immutableEntry(entry.getKey(), binding);
        resultBuilder.add(newEntry);
      }
      return resultBuilder.build();
    }

    @Override
    public boolean permitsDuplicates() {
      if (bindingSelection.isInitialized()) {
        return bindingSelection.permitsDuplicates();
      } else {
        throw new UnsupportedOperationException(
            "permitsDuplicates() not supported for module bindings");
      }
    }

    @Override
    public boolean containsElement(Element element) {
      return bindingSelection.containsElement(element);
    }
  }

  /**
   * Binds {@code Map<K, Set<V>>} and {{@code Map<K, Set<Provider<V>>>}.
   *
   * <p>This will only exist if permitDuplicates() is called.
   */
  static final class MultimapBinder<K, V> implements Module {
    private final BindingSelection<K, V> bindingSelection;

    private MultimapBinder(BindingSelection<K, V> bindingSelection) {
      this.bindingSelection = bindingSelection;
    }

    @SuppressWarnings({"unchecked", "rawtypes"}) // we use raw Key to link bindings together.
    @Override
    public void configure(Binder binder) {
      // Binds a Map<K, Set<Provider<V>>>
      Key<Map<K, Set<Provider<V>>>> providerSetMultimapKey =
          bindingSelection.getProviderSetMultimapKey();
      binder
          .bind(providerSetMultimapKey)
          .toProvider(new RealProviderMultimapProvider<K, V>(bindingSelection.getMapKey()));

      // Provide links from a few different public keys to the providerMultimapKey.
      // The collection this exposes is internally an ImmutableMap, so it's OK to massage
      // the guice Provider to jakarta Provider in the value (since the guice Provider implements
      // jakarta Provider).
      binder
          .bind(bindingSelection.getJakartaProviderSetMultimapKey())
          .to((Key) providerSetMultimapKey);

      binder
          .bind(bindingSelection.getProviderCollectionMultimapKey())
          .to((Key) providerSetMultimapKey);

      binder
          .bind(bindingSelection.getJakartaProviderCollectionMultimapKey())
          .to((Key) providerSetMultimapKey);

      // Binds a Map<K, Set<V>>
      binder
          .bind(bindingSelection.getMultimapKey())
          .toProvider(new RealMultimapProvider(bindingSelection.getMapKey()));
    }

    @Override
    public int hashCode() {
      return bindingSelection.hashCode();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof MultimapBinder
          && ((MultimapBinder<?, ?>) o).bindingSelection.equals(bindingSelection);
    }

    private static final class RealProviderMultimapProvider<K, V>
        extends RealMultimapBinderProviderWithDependencies<K, V, Map<K, Set<Provider<V>>>> {
      private Map<K, Set<Provider<V>>> multimapOfProviders;

      private RealProviderMultimapProvider(Key<Map<K, V>> mapKey) {
        super(mapKey);
      }

      @Override
      public ImmutableSet<Dependency<?>> getDependencies() {
        return isInitialized()
            ? buildMultimapDependencies(
                bindingSelection.getMultimapBindings(), /* asProviders= */ true)
            : RealMapBinder.MODULE_DEPENDENCIES;
      }

      @Override
      protected void doInitialize(InjectorImpl injector, Errors errors) {
        ImmutableMap.Builder<K, Set<Provider<V>>> multimapOfProvidersBuilder =
            ImmutableMap.builderWithExpectedSize(bindingSelection.getMultimapBindings().size());
        for (Map.Entry<K, Set<Binding<V>>> entry :
            bindingSelection.getMultimapBindings().entrySet()) {
          ImmutableSet.Builder<Provider<V>> providersBuilder =
              ImmutableSet.builderWithExpectedSize(entry.getValue().size());
          for (Binding<V> binding : entry.getValue()) {
            providersBuilder.add(binding.getProvider());
          }

          multimapOfProvidersBuilder.put(entry.getKey(), providersBuilder.build());
        }
        multimapOfProviders = multimapOfProvidersBuilder.buildOrThrow();
      }

      @Override
      protected Map<K, Set<Provider<V>>> doProvision(
          InternalContext context, Dependency<?> dependency) {
        return multimapOfProviders;
      }

      @Override
      boolean isInvariant(int remainingHops) {
        return provisionCallback == null && multimapOfProviders != null;
      }

      @Nullable
      @Override
      Map<K, Set<Provider<V>>> peekCachedInvariantValue() {
        return provisionCallback == null ? multimapOfProviders : null;
      }

      @Override
      Provider<Map<K, Set<Provider<V>>>> doMakeProvider(
          InjectorImpl injector, Object keyOrDependency) {
        return InternalFactory.makeProviderFor(multimapOfProviders, this);
      }

      @Override
      protected MethodHandle doGetHandle(LinkageContext context) {
        return InternalMethodHandles.constantFactoryGetHandle(multimapOfProviders);
      }
    }

    private static final class RealMultimapProvider<K, V>
        extends RealMultimapBinderProviderWithDependencies<K, V, Map<K, Set<V>>> {

      /**
       * A simple class to hold a key and the associated bindings as an array.
       *
       * <p>Arrays are used for performance.
       */
      private static final class PerKeyData<K, V> {
        private final K key;
        private final Binding<V>[] bindings;
        private final SingleParameterInjector<V>[] injectors;

        private PerKeyData(K key, Binding<V>[] bindings, SingleParameterInjector<V>[] injectors) {
          Preconditions.checkArgument(bindings.length == injectors.length);

          this.key = key;
          this.bindings = bindings;
          this.injectors = injectors;
        }
      }

      private PerKeyData<K, V>[] perKeyDatas;

      /**
       * Lazily cached {@link ImmutableMap} of {@link ImmutableSet}s when every entry factory is
       * invariant and provisions cleanly without circular proxies, or {@link
       * InternalFactory#NOT_CACHEABLE} when non-invariant.
       */
      @LazyInit private volatile Object cachedMultimap;

      private RealMultimapProvider(Key<Map<K, V>> mapKey) {
        super(mapKey);
      }

      private boolean areAllEntriesInvariant(PerKeyData<K, V>[] localPerKeyDatas, int depth) {
        if (depth <= 0) {
          return false;
        }
        for (int i = 0; i < localPerKeyDatas.length; i++) {
          if (!InternalFactory.areAllInvariant(localPerKeyDatas[i].injectors, depth)) {
            return false;
          }
        }
        return true;
      }

      @SuppressWarnings("ReferenceEquality") // Sentinel identity check against NOT_CACHEABLE.
      private boolean isCacheable(int remainingHops) {
        if (!isInitialized()) {
          return false;
        }
        PerKeyData<K, V>[] localPerKeyDatas = perKeyDatas;
        if (localPerKeyDatas == null) {
          return false;
        } else if (localPerKeyDatas.length == 0) {
          return true;
        }
        Object cached = cachedMultimap;
        if (cached == InternalFactory.NOT_CACHEABLE) {
          return false;
        } else if (cached != null) {
          return true;
        } else if (remainingHops <= 0) {
          return false;
        } else if (areAllEntriesInvariant(localPerKeyDatas, remainingHops - 1)) {
          return true;
        } else {
          if (remainingHops == InternalFactory.MAX_INVARIANT_DEPTH) {
            cachedMultimap = InternalFactory.NOT_CACHEABLE;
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
        "unchecked", // Non-sentinel cachedMultimap always holds ImmutableMap<K, Set<V>>.
      })
      Map<K, Set<V>> peekCachedInvariantValue() {
        if (!isInitialized() || provisionCallback != null || perKeyDatas == null) {
          return null;
        } else if (perKeyDatas.length == 0) {
          return ImmutableMap.of();
        } else {
          Object cached = cachedMultimap;
          return (cached != null && cached != InternalFactory.NOT_CACHEABLE)
              ? (Map<K, Set<V>>) cached
              : null;
        }
      }

      @Override
      public ImmutableSet<Dependency<?>> getDependencies() {
        return isInitialized()
            ? buildMultimapDependencies(
                bindingSelection.getMultimapBindings(), /* asProviders= */ false)
            : RealMapBinder.MODULE_DEPENDENCIES;
      }

      @Override
      protected void doInitialize(InjectorImpl injector, Errors errors) throws ErrorsException {
        @SuppressWarnings({"unchecked", "rawtypes"})
        PerKeyData<K, V>[] typedPerKeyData =
            new PerKeyData[bindingSelection.getMapBindings().size()];
        perKeyDatas = typedPerKeyData;
        List<Dependency<?>> dependenciesForKey = Lists.newArrayList();
        int i = 0;
        for (Map.Entry<K, Set<Binding<V>>> entry :
            bindingSelection.getMultimapBindings().entrySet()) {
          // Clear the list of dependencies because we're reusing it for each different key
          dependenciesForKey.clear();

          Set<Binding<V>> bindings = entry.getValue();
          @SuppressWarnings({"unchecked", "rawtypes"})
          Binding<V>[] typedBindings = new Binding[bindings.size()];
          Binding<V>[] bindingsArray = typedBindings;
          int j = 0;
          for (Binding<V> binding : bindings) {
            dependenciesForKey.add(Dependency.get(binding.getKey()));
            bindingsArray[j] = binding;
            j++;
          }

          @SuppressWarnings("unchecked")
          SingleParameterInjector<V>[] injectors =
              (SingleParameterInjector<V>[])
                  injector.getParametersInjectors(dependenciesForKey, errors);

          perKeyDatas[i] = new PerKeyData<>(entry.getKey(), bindingsArray, injectors);
          i++;
        }
      }

      @Override
      @SuppressWarnings("ReferenceEquality") // Sentinel identity check against NOT_CACHEABLE.
      protected Map<K, Set<V>> doProvision(InternalContext context, Dependency<?> dependency)
          throws InternalProvisionException {
        PerKeyData<K, V>[] localPerKeyDatas = perKeyDatas;
        if (localPerKeyDatas.length == 0) {
          return ImmutableMap.of();
        }

        Object cached = cachedMultimap;
        if (cached != null && cached != InternalFactory.NOT_CACHEABLE) {
          @SuppressWarnings(
              "unchecked") // Non-sentinel cachedMultimap holds ImmutableMap<K, Set<V>>.
          Map<K, Set<V>> cachedResult = (Map<K, Set<V>>) cached;
          return cachedResult;
        }

        boolean canCache = cached == null && isCacheable(InternalFactory.MAX_INVARIANT_DEPTH);

        ImmutableMap.Builder<K, Set<V>> resultBuilder =
            ImmutableMap.builderWithExpectedSize(localPerKeyDatas.length);
        boolean sawUncacheableValue = false;

        for (PerKeyData<K, V> perKeyData : localPerKeyDatas) {
          SingleParameterInjector<V>[] injectors = perKeyData.injectors;
          if (injectors.length == 1) {
            V value = injectors[0].inject(context);
            if (value == null) {
              throw createNullValueException(perKeyData.key, perKeyData.bindings[0].getSource());
            }
            if (canCache
                && !sawUncacheableValue
                && !InternalFactory.isPublishedInvariantValue(injectors[0].getFactory(), value)) {
              sawUncacheableValue = true;
            }
            resultBuilder.put(perKeyData.key, ImmutableSet.of(value));
          } else {
            ImmutableSet.Builder<V> bindingsBuilder =
                ImmutableSet.builderWithExpectedSize(injectors.length);
            for (int i = 0; i < injectors.length; i++) {
              SingleParameterInjector<V> injector = injectors[i];
              V value = injector.inject(context);

              if (value == null) {
                throw createNullValueException(perKeyData.key, perKeyData.bindings[i].getSource());
              }
              if (canCache
                  && !sawUncacheableValue
                  && !InternalFactory.isPublishedInvariantValue(injector.getFactory(), value)) {
                sawUncacheableValue = true;
              }

              bindingsBuilder.add(value);
            }

            resultBuilder.put(perKeyData.key, bindingsBuilder.build());
          }
        }

        ImmutableMap<K, Set<V>> result = resultBuilder.buildOrThrow();
        if (canCache && !sawUncacheableValue) {
          // Safe publication: ImmutableMap of ImmutableSets published via volatile write.
          cachedMultimap = result;
        }
        return result;
      }

      @Override
      Provider<Map<K, Set<V>>> doMakeProvider(InjectorImpl injector, Object keyOrDependency) {
        if (perKeyDatas.length == 0) {
          return InternalFactory.makeProviderFor(ImmutableMap.of(), this);
        } else if (isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)) {
          return InternalFactory.makeInvariantCachingProvider(this, injector, keyOrDependency);
        } else {
          return InternalFactory.makeDefaultProvider(this, injector, keyOrDependency);
        }
      }

      @Override
      protected MethodHandle doGetHandle(LinkageContext context) {
        if (perKeyDatas.length == 0) {
          return InternalMethodHandles.constantFactoryGetHandle(ImmutableMap.of());
        }
        List<Map.Entry<K, MethodHandle>> entries = new ArrayList<>(perKeyDatas.length);
        for (PerKeyData<K, V> perKeyData : perKeyDatas) {
          // Accumulate the elements for each key.
          List<MethodHandle> elementHandles = new ArrayList<>(perKeyData.injectors.length);
          for (int j = 0; j < perKeyData.injectors.length; j++) {
            SingleParameterInjector<V> injector = perKeyData.injectors[j];
            MethodHandle elementHandle = injector.getInjectHandle(context);
            // Null check each element.
            elementHandle =
                MethodHandles.filterReturnValue(
                    elementHandle,
                    MethodHandles.insertArguments(
                        MAYBE_THROW_NULL_VALUE_EXCEPTION_MH,
                        1,
                        perKeyData.key,
                        perKeyData.bindings[j].getSource()));
            elementHandles.add(elementHandle);
          }
          // Construct the set of the values and add it to the map.
          entries.add(
              Maps.immutableEntry(
                  perKeyData.key, InternalMethodHandles.buildImmutableSetFactory(elementHandles)));
        }

        return MethodHandles.dropArguments(buildImmutableMapFactory(entries), 1, Dependency.class);
      }
    }
  }

  /** A factory for a {@code Map.Entry<K, Provider<V>>}. */
  // VisibleForTesting
  static final class ProviderMapEntry<K, V>
      extends InternalProviderInstanceBindingImpl.Factory<Map.Entry<K, Provider<V>>> {
    private final K key;
    private final Key<V> valueKey;
    private Map.Entry<K, Provider<V>> entry;

    ProviderMapEntry(K key, Key<V> valueKey) {
      super(InitializationTiming.EAGER);
      this.key = key;
      this.valueKey = valueKey;
    }

    @Override
    public Set<Dependency<?>> getDependencies() {
      // The dependencies are Key<Provider<V>>
      return ImmutableSet.<Dependency<?>>of(Dependency.get(getKeyOfProvider(valueKey)));
    }

    @Override
    void initialize(InjectorImpl injector, Errors errors) {
      Binding<V> valueBinding = injector.getExistingBinding(valueKey);
      entry = Maps.immutableEntry(key, valueBinding.getProvider());
    }

    @Override
    protected Map.Entry<K, Provider<V>> doProvision(
        InternalContext context, Dependency<?> dependency) {
      return entry;
    }

    @Override
    boolean isInvariant(int remainingHops) {
      return provisionCallback == null && entry != null;
    }

    @Nullable
    @Override
    Map.Entry<K, Provider<V>> peekCachedInvariantValue() {
      return provisionCallback == null ? entry : null;
    }

    @Override
    protected MethodHandle doGetHandle(LinkageContext context) {
      return InternalMethodHandles.constantFactoryGetHandle(entry);
    }

    K getKey() {
      return key;
    }

    Key<V> getValueKey() {
      return valueKey;
    }

    @Override
    public boolean equals(Object obj) {
      if (obj instanceof ProviderMapEntry) {
        ProviderMapEntry<?, ?> o = (ProviderMapEntry<?, ?>) obj;
        return key.equals(o.key) && valueKey.equals(o.valueKey);
      }
      return false;
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(key, valueKey);
    }

    @Override
    public String toString() {
      return "ProviderMapEntry(" + key + ", " + valueKey + ")";
    }
  }

  /** A base class for ProviderWithDependencies that need equality based on a specific object. */
  private abstract static class RealMapBinderProviderWithDependencies<K, V, P>
      extends InternalProviderInstanceBindingImpl.Factory<P> {
    final BindingSelection<K, V> bindingSelection;
    private boolean initialized = false;

    final boolean isInitialized() {
      return initialized;
    }

    private RealMapBinderProviderWithDependencies(BindingSelection<K, V> bindingSelection) {
      // While MapBinders only depend on bindings created in modules so we could theoretically
      // initialize eagerly, they also depend on
      // 1. findBindingsByType returning results
      // 2. being able to call BindingImpl.acceptTargetVisitor
      // neither of those is available during eager initialization, so we use DELAYED
      super(InitializationTiming.DELAYED);

      this.bindingSelection = bindingSelection;
    }

    @Override
    final void initialize(InjectorImpl injector, Errors errors) throws ErrorsException {
      if (!initialized) {
        if (bindingSelection.tryInitialize(injector, errors)) {
          doInitialize(injector, errors);
          initialized = true; // only set this if we actually initialized.
        }
      }
    }

    @Override
    public final Provider<P> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
      // The !initialized case typically means that an error was encountered during initialization
      // so use a trivial implementation
      if (initialized) {
        return doMakeProvider(injector, dependency);
      }
      return super.makeProvider(injector, dependency);
    }

    @Override
    final Provider<P> makeProviderForKey(InjectorImpl injector, Key<?> key) {
      if (initialized) {
        return doMakeProvider(injector, key);
      }
      return super.makeProviderForKey(injector, key);
    }

    /**
     * Initialize the factory. BindingSelection is guaranteed to be initialized at this point and
     * this will be called prior to any provisioning.
     */
    protected abstract void doInitialize(InjectorImpl injector, Errors errors)
        throws ErrorsException;

    abstract Provider<P> doMakeProvider(InjectorImpl injector, Object keyOrDependency);

    @Override
    public boolean equals(Object obj) {
      return obj != null
          && this.getClass() == obj.getClass()
          && bindingSelection.equals(
              ((RealMapBinderProviderWithDependencies<?, ?, ?>) obj).bindingSelection);
    }

    @Override
    public int hashCode() {
      return bindingSelection.hashCode();
    }
  }

  /**
   * A base class for ProviderWithDependencies that need equality based on a specific object.
   *
   * <p>This differs from {@link RealMapBinderProviderWithDependencies} in that it gets the {@code
   * bindingSelection} from the injector at initialization time, rather than in the constructor.
   * This is done to allow all the providers to operate on the same instance of the {@link
   * BindingSelection}.
   */
  private abstract static class RealMultimapBinderProviderWithDependencies<K, V, P>
      extends InternalProviderInstanceBindingImpl.Factory<P> {
    final Key<Map<K, V>> mapKey;
    BindingSelection<K, V> bindingSelection;
    private boolean initialized = false;

    boolean isInitialized() {
      return initialized;
    }

    private RealMultimapBinderProviderWithDependencies(Key<Map<K, V>> mapKey) {
      // While MapBinders only depend on bindings created in modules so we could theoretically
      // initialize eagerly, they also depend on
      // 1. findBindingsByType returning results
      // 2. being able to call BindingImpl.acceptTargetVisitor
      // neither of those is available during eager initialization, so we use DELAYED
      super(InitializationTiming.DELAYED);

      this.mapKey = mapKey;
    }

    /**
     * This will get the authoritative {@link BindingSelection} from the map provider. This
     * guarantees that everyone has the same instance of the bindingSelection and sees consistent
     * state.
     */
    @Override
    final void initialize(InjectorImpl injector, Errors errors) throws ErrorsException {
      if (initialized) {
        return;
      }
      Binding<Map<K, V>> mapBinding = injector.getExistingBinding(mapKey);
      ProviderInstanceBinding<Map<K, V>> providerInstanceBinding =
          (ProviderInstanceBinding<Map<K, V>>) mapBinding;
      @SuppressWarnings("unchecked")
      ExtensionRealMapProvider<K, V> mapProvider =
          (ExtensionRealMapProvider<K, V>) providerInstanceBinding.getUserSuppliedProvider();

      this.bindingSelection = mapProvider.getBindingSelection();

      if (bindingSelection.tryInitialize(injector, errors)) {
        doInitialize(injector, errors);
        initialized = true; // only set this if we actually initialized.
      }
    }

    @Override
    public final Provider<P> makeProvider(InjectorImpl injector, Dependency<?> dependency) {
      if (initialized) {
        return doMakeProvider(injector, dependency);
      }
      return super.makeProvider(injector, dependency);
    }

    @Override
    final Provider<P> makeProviderForKey(InjectorImpl injector, Key<?> key) {
      if (initialized) {
        return doMakeProvider(injector, key);
      }
      return super.makeProviderForKey(injector, key);
    }

    abstract Provider<P> doMakeProvider(InjectorImpl injector, Object keyOrDependency);

    /**
     * Initialize the factory. BindingSelection is guaranteed to be initialized at this point and
     * this will be called prior to any provisioning.
     */
    abstract void doInitialize(InjectorImpl injector, Errors errors) throws ErrorsException;

    @Override
    public boolean equals(Object obj) {
      return obj != null
          && this.getClass() == obj.getClass()
          && mapKey.equals(((RealMultimapBinderProviderWithDependencies<?, ?, ?>) obj).mapKey);
    }

    @Override
    public int hashCode() {
      return mapKey.hashCode();
    }
  }

  private static final MethodHandle MAYBE_THROW_NULL_VALUE_EXCEPTION_MH =
      InternalMethodHandles.findStaticOrDie(
          RealMapBinder.class,
          "maybeThrowNullValueException",
          methodType(Object.class, Object.class, Object.class, Object.class));

  @Keep
  static Object maybeThrowNullValueException(Object value, Object key, Object source)
      throws InternalProvisionException {
    if (value == null) {
      throw createNullValueException(key, source);
    }
    return value;
  }

  private static <K> InternalProvisionException createNullValueException(K key, Object source) {
    return InternalProvisionException.create(
        ErrorId.NULL_VALUE_IN_MAP,
        "Map injection failed due to null value for key \"%s\", bound at: %s",
        key,
        source);
  }
}
