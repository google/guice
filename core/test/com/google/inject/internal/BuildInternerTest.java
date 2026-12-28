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

import static com.google.common.truth.Truth.assertThat;
import static com.google.inject.internal.GuiceInternal.GUICE_INTERNAL;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.inject.AbstractModule;
import com.google.inject.Asserts;
import com.google.inject.Binder;
import com.google.inject.Binding;
import com.google.inject.BindingAnnotation;
import com.google.inject.ConfigurationException;
import com.google.inject.CreationException;
import com.google.inject.Guice;
import com.google.inject.ImplementedBy;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.MembersInjector;
import com.google.inject.Module;
import com.google.inject.PrivateModule;
import com.google.inject.ProvidedBy;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.ProvisionException;
import com.google.inject.RestrictedBindingSource;
import com.google.inject.Scope;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.InternalFlags.IncludeStackTraceOption;
import com.google.inject.internal.RealMapBinder.ProviderMapEntry;
import com.google.inject.internal.util.SourceProvider;
import com.google.inject.matcher.Matchers;
import com.google.inject.multibindings.MapBinder;
import com.google.inject.multibindings.MapBinderBinding;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.multibindings.MultibinderBinding;
import com.google.inject.multibindings.MultibindingsTargetVisitor;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.multibindings.OptionalBinderBinding;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.ConstructorBinding;
import com.google.inject.spi.DefaultBindingTargetVisitor;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.ElementSource;
import com.google.inject.spi.Elements;
import com.google.inject.spi.HasDependencies;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.InjectionRequest;
import com.google.inject.spi.InstanceBinding;
import com.google.inject.spi.LinkedKeyBinding;
import com.google.inject.spi.MembersInjectorLookup;
import com.google.inject.spi.Message;
import com.google.inject.spi.ModuleAnnotatedMethodScanner;
import com.google.inject.spi.PrivateElements;
import com.google.inject.spi.ProviderInstanceBinding;
import com.google.inject.spi.ProviderKeyBinding;
import com.google.inject.spi.ProviderLookup;
import com.google.inject.spi.ProvidesMethodBinding;
import com.google.inject.spi.ProvidesMethodTargetVisitor;
import com.google.inject.spi.TypeEncounter;
import com.google.inject.spi.TypeListener;
import com.google.inject.util.Modules;
import com.google.inject.util.Types;
import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit and integration tests for {@link BuildInterner}. */
@RunWith(JUnit4.class)
public final class BuildInternerTest {

  @Retention(RUNTIME)
  @BindingAnnotation
  private @interface MarkerAnn {}

  @RestrictedBindingSource.Permit
  @Retention(RUNTIME)
  private @interface TestPermit {}

  @BindingAnnotation
  @RestrictedBindingSource(
      explanation = "Restricted binding for test",
      permits = {TestPermit.class})
  @Retention(RUNTIME)
  private @interface RestrictedAnn {}

  @Retention(RUNTIME)
  private @interface CustomProvides {}

  private static MarkerAnn newMarkerInstance() {
    return new MarkerAnn() {
      @Override
      public Class<? extends Annotation> annotationType() {
        return MarkerAnn.class;
      }

      @Override
      public int hashCode() {
        return 0;
      }

      @Override
      public boolean equals(Object obj) {
        return obj instanceof MarkerAnn;
      }
    };
  }

  private static class GenericBox<T> {
    @Inject T value;

    GenericBox() {}

    @Inject
    void setExtra(List<T> extra) {
      assertNotNull(extra);
    }
  }

  private static class UnboundMembersTarget<T> {
    @Inject T value;
  }

  private static class UnboundJitService<T> {
    @Inject
    UnboundJitService() {}
  }

  private static class UnboundJitTrigger {
    @Inject
    UnboundJitTrigger() {}
  }

  private static class HelperTarget {
    @Inject
    HelperTarget() {}
  }

  private static class InstanceWithInjectedField {
    @Inject List<String> items;
  }

  private static class ProviderWithInjectedField implements Provider<List<String>> {
    @Inject
    @Named("elem")
    List<String> elem;

    @Override
    public List<String> get() {
      return elem;
    }
  }

  private static class StaticListProvider implements Provider<List<String>> {
    @Inject
    StaticListProvider() {}

    @Override
    public List<String> get() {
      return ImmutableList.of("providerKey");
    }
  }

  private static class ServiceWithDeps {
    @Inject
    @SuppressWarnings("UnusedVariable") // Intentionally triggers CreationException when unbound.
    ServiceWithDeps(List<String> list, @MarkerAnn String marked) {}
  }

  private static class StaticMissingTarget {
    @Inject
    @SuppressWarnings("UnusedVariable") // Intentionally triggers CreationException for missing dep.
    static void captureMissing(@Named("missingStatic") List<String> missing) {}
  }

  private static class MissingStaticCtorConsumer {
    @Inject
    @SuppressWarnings("UnusedVariable") // Intentionally triggers CreationException for missing dep.
    MissingStaticCtorConsumer(@Named("missingStatic") List<String> missing) {}
  }

  private static class GenericMissingBox<T> {
    @Inject
    @Named("missingReq")
    List<T> missing;
  }

  private static class MissingReqCtorConsumer {
    @Inject
    @SuppressWarnings("UnusedVariable") // Intentionally triggers CreationException for missing dep.
    MissingReqCtorConsumer(@Named("missingReq") List<String> missing) {}
  }

  @ProvidedBy(ProvidedServiceProvider.class)
  private interface ProvidedService {
    String label();
  }

  private static class ProvidedServiceProvider implements Provider<ProvidedService> {
    @Inject
    ProvidedServiceProvider() {}

    @Override
    public ProvidedService get() {
      return () -> "providedBy";
    }
  }

  private static class ProvidedServiceConsumer {
    final ProvidedService service;

    @Inject
    ProvidedServiceConsumer(ProvidedService service) {
      this.service = service;
    }
  }

  @ImplementedBy(ImplementedServiceImpl.class)
  private interface ImplementedService {
    String label();
  }

  private static class ImplementedServiceImpl implements ImplementedService {
    @Inject
    ImplementedServiceImpl() {}

    @Override
    public String label() {
      return "implementedBy";
    }
  }

  private static class ImplementedServiceConsumer {
    final ImplementedService service;

    @Inject
    ImplementedServiceConsumer(ImplementedService service) {
      this.service = service;
    }
  }

  private static class JitTypeLiteralConsumer {
    final TypeLiteral<List<String>> typeLiteral;

    @Inject
    JitTypeLiteralConsumer(TypeLiteral<List<String>> typeLiteral) {
      this.typeLiteral = typeLiteral;
    }
  }

  private static class JitUnboundMembersConsumer {
    final MembersInjector<UnboundMembersTarget<List<String>>> membersInjector;
    final TypeLiteral<UnboundMembersTarget<List<String>>> typeLiteral;

    @Inject
    JitUnboundMembersConsumer(
        MembersInjector<UnboundMembersTarget<List<String>>> membersInjector,
        TypeLiteral<UnboundMembersTarget<List<String>>> typeLiteral) {
      this.membersInjector = membersInjector;
      this.typeLiteral = typeLiteral;
    }
  }

  private static class HelperModule extends AbstractModule {
    private final String name;

    HelperModule(String name) {
      this.name = name;
    }

    @Override
    protected void configure() {
      bind(String.class).annotatedWith(Names.named(name)).toInstance(name);
    }
  }

  private static class WrapperModule extends AbstractModule {
    private final Module inner;

    WrapperModule(Module inner) {
      this.inner = inner;
    }

    @Override
    protected void configure() {
      install(inner);
    }
  }

  @TestPermit
  private static class PermittedRestrictedChildModule extends AbstractModule {
    @Override
    protected void configure() {
      bind(String.class).annotatedWith(RestrictedAnn.class).toInstance("restricted-ok");
    }
  }

  private static class UnpermittedRestrictedChildModule extends AbstractModule {
    @Override
    protected void configure() {
      bind(String.class).annotatedWith(RestrictedAnn.class).toInstance("restricted-child");
    }
  }

  @TestPermit
  private static class PermittedPrivateModule extends PrivateModule {
    @Override
    protected void configure() {
      install(new UnpermittedRestrictedChildModule());
      expose(String.class).annotatedWith(RestrictedAnn.class);
    }
  }

  private static class UnpermittedPrivateModule extends PrivateModule {
    @Override
    protected void configure() {
      install(new UnpermittedRestrictedChildModule());
    }
  }

  private static final class CapturingCustomScanner extends ModuleAnnotatedMethodScanner {
    final AtomicReference<Key<?>> capturedInputKey = new AtomicReference<>();
    final AtomicReference<InjectionPoint> capturedInjectionPoint = new AtomicReference<>();

    @Override
    public ImmutableSet<? extends Class<? extends Annotation>> annotationClasses() {
      return ImmutableSet.of(CustomProvides.class);
    }

    @Override
    @SuppressWarnings("unchecked") // test scanner only binds List<String> methods
    public <T> Key<T> prepareMethod(
        Binder binder,
        Annotation annotation,
        Key<T> key,
        InjectionPoint injectionPoint,
        Object moduleInstance) {
      capturedInputKey.set(key);
      capturedInjectionPoint.set(injectionPoint);
      return (Key<T>) new Key<List<String>>(Names.named("scanned")) {};
    }
  }

  private static <T> MultibinderBinding<?> getMultibinderBinding(Binding<T> binding) {
    return binding.acceptTargetVisitor(
        new MultibindingSpiExtractor<T, MultibinderBinding<?>>() {
          @Override
          public MultibinderBinding<?> visit(MultibinderBinding<? extends T> multibinding) {
            return multibinding;
          }
        });
  }

  private static <T> MapBinderBinding<?> getMapBinderBinding(Binding<T> binding) {
    return binding.acceptTargetVisitor(
        new MultibindingSpiExtractor<T, MapBinderBinding<?>>() {
          @Override
          public MapBinderBinding<?> visit(MapBinderBinding<? extends T> mapbinding) {
            return mapbinding;
          }
        });
  }

  private static <T> OptionalBinderBinding<?> getOptionalBinderBinding(Binding<T> binding) {
    return binding.acceptTargetVisitor(
        new MultibindingSpiExtractor<T, OptionalBinderBinding<?>>() {
          @Override
          public OptionalBinderBinding<?> visit(
              OptionalBinderBinding<? extends T> optionalbinding) {
            return optionalbinding;
          }
        });
  }

  private static <T> ProvidesMethodBinding<?> getProvidesMethodBinding(Binding<T> binding) {
    return binding.acceptTargetVisitor(
        new ProvidesMethodSpiExtractor<T>() {
          @Override
          public ProvidesMethodBinding<?> visit(
              ProvidesMethodBinding<? extends T> providesMethodBinding) {
            return providesMethodBinding;
          }
        });
  }

  private static class ProvidesMethodSpiExtractor<T>
      extends DefaultBindingTargetVisitor<T, ProvidesMethodBinding<?>>
      implements ProvidesMethodTargetVisitor<T, ProvidesMethodBinding<?>> {
    @Override
    public ProvidesMethodBinding<?> visit(
        ProvidesMethodBinding<? extends T> providesMethodBinding) {
      return null;
    }
  }

  private static class MultibindingSpiExtractor<T, R> extends DefaultBindingTargetVisitor<T, R>
      implements MultibindingsTargetVisitor<T, R> {
    @Override
    public R visit(MultibinderBinding<? extends T> multibinding) {
      return null;
    }

    @Override
    public R visit(MapBinderBinding<? extends T> mapbinding) {
      return null;
    }

    @Override
    public R visit(OptionalBinderBinding<? extends T> optionalbinding) {
      return null;
    }
  }

  private static ImmutableList<Dependency<?>> findProviderLookupDependencies(
      List<Element> elements, Key<?> targetKey) {
    ImmutableList.Builder<Dependency<?>> result = ImmutableList.builder();
    for (Element element : elements) {
      if (element instanceof ProviderLookup) {
        ProviderLookup<?> lookup = (ProviderLookup<?>) element;
        if (lookup.getKey().equals(targetKey)) {
          result.add(lookup.getDependency());
        }
      }
    }
    return result.build();
  }

  private static ImmutableList<MembersInjectorLookup<?>> findMembersInjectorLookups(
      List<Element> elements, TypeLiteral<?> targetType) {
    ImmutableList.Builder<MembersInjectorLookup<?>> result = ImmutableList.builder();
    for (Element element : elements) {
      if (element instanceof MembersInjectorLookup) {
        MembersInjectorLookup<?> lookup = (MembersInjectorLookup<?>) element;
        if (lookup.getType().equals(targetType)) {
          result.add(lookup);
        }
      }
    }
    return result.build();
  }

  private static Dependency<?> findDependencySourceInMessages(
      Collection<Message> messages, Key<?> key) {
    for (Message message : messages) {
      for (Object source : message.getSources()) {
        if (source instanceof Dependency) {
          Dependency<?> dep = (Dependency<?>) source;
          if (dep.getKey().equals(key)) {
            return dep;
          }
        }
      }
    }
    throw new AssertionError("No Dependency source for key " + key + " in messages: " + messages);
  }

  private static Dependency<?> findDependencyFromDeclaringClassInMessages(
      Collection<Message> messages, Class<?> declaringClass) {
    for (Message message : messages) {
      for (Object source : message.getSources()) {
        if (source instanceof Dependency) {
          Dependency<?> dep = (Dependency<?>) source;
          if (dep.getInjectionPoint() != null
              && dep.getInjectionPoint().getMember().getDeclaringClass().equals(declaringClass)) {
            return dep;
          }
        }
      }
    }
    throw new AssertionError("No Dependency from " + declaringClass + " in messages: " + messages);
  }

  private static InjectionPoint findInjectionPointFromDeclaringClassInMessages(
      Collection<Message> messages, Class<?> declaringClass) {
    for (Message message : messages) {
      for (Object source : message.getSources()) {
        if (source instanceof InjectionPoint) {
          InjectionPoint ip = (InjectionPoint) source;
          if (ip.getMember().getDeclaringClass().equals(declaringClass)) {
            return ip;
          }
        }
      }
    }
    throw new AssertionError(
        "No InjectionPoint from " + declaringClass + " in messages: " + messages);
  }

  @Test
  public void canonicalize_internsNestedParameterizedTypes() {
    BuildInterner interner = new BuildInterner();
    Type first = Types.listOf(Types.setOf(String.class));
    Type second = Types.listOf(Types.setOf(String.class));
    assertNotSame(first, second);

    Type canonicalFirst = MoreTypes.canonicalize(first, interner);
    Type canonicalSecond = MoreTypes.canonicalize(second, interner);
    assertSame(canonicalFirst, canonicalSecond);

    Type outerWithDifferentChild =
        new MoreTypes.ParameterizedTypeImpl(null, List.class, Types.setOf(String.class));
    assertSame(canonicalFirst, MoreTypes.canonicalize(outerWithDifferentChild, interner));
  }

  @Test
  public void canonicalize_internsOwnedParameterizedTypes() {
    BuildInterner interner = new BuildInterner();
    Type first =
        Types.newParameterizedTypeWithOwner(
            Map.class, Map.Entry.class, String.class, Types.listOf(Integer.class));
    Type second =
        Types.newParameterizedTypeWithOwner(
            Map.class, Map.Entry.class, String.class, Types.listOf(Integer.class));
    assertNotSame(first, second);

    assertSame(MoreTypes.canonicalize(first, interner), MoreTypes.canonicalize(second, interner));
  }

  @Test
  public void canonicalize_internsGenericArrayTypes() {
    BuildInterner interner = new BuildInterner();
    assertSame(
        MoreTypes.canonicalize(String[].class, interner),
        MoreTypes.canonicalize(Types.arrayOf(String.class), interner));
  }

  @Test
  public void canonicalize_internsUpperBoundedWildcardTypes() {
    BuildInterner interner = new BuildInterner();
    assertSame(
        MoreTypes.canonicalize(Types.subtypeOf(Number.class), interner),
        MoreTypes.canonicalize(Types.subtypeOf(Number.class), interner));
  }

  @Test
  public void canonicalize_internsLowerBoundedWildcardTypes() {
    BuildInterner interner = new BuildInterner();
    assertSame(
        MoreTypes.canonicalize(Types.supertypeOf(Integer.class), interner),
        MoreTypes.canonicalize(Types.supertypeOf(Integer.class), interner));
  }

  @Test
  public void canonicalizeForKey_stripsAnonymousTypeLiteralSubclass() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<List<String>> anonymous = new TypeLiteral<List<String>>() {};
    TypeLiteral<?> direct = TypeLiteral.get(Types.listOf(String.class));

    TypeLiteral<List<String>> canonical = MoreTypes.canonicalizeForKey(anonymous, interner);
    assertSame(TypeLiteral.class, canonical.getClass());
    assertSame(canonical, MoreTypes.canonicalizeForKey(direct, interner));
  }

  @Test
  public void canonicalizeForKey_rewritesJakartaProviderToGuiceProvider() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<Provider<List<String>>> guiceProvider =
        new TypeLiteral<Provider<List<String>>>() {};
    TypeLiteral<jakarta.inject.Provider<List<String>>> jakartaProvider =
        new TypeLiteral<jakarta.inject.Provider<List<String>>>() {};

    assertSame(
        MoreTypes.canonicalizeForKey(guiceProvider, interner),
        MoreTypes.canonicalizeForKey(jakartaProvider, interner));
  }

  @Test
  public void canonicalizeForKey_boxesPrimitiveTypes() {
    BuildInterner interner = new BuildInterner();
    assertSame(
        MoreTypes.canonicalizeForKey(TypeLiteral.get(int.class), interner),
        MoreTypes.canonicalizeForKey(TypeLiteral.get(Integer.class), interner));
  }

  @Test
  public void canonicalizeForKey_rejectsUnresolvedTypeVariable() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<?> typeVarList =
        TypeLiteral.get(Types.listOf(GenericBox.class.getTypeParameters()[0]));
    assertThrows(
        ConfigurationException.class, () -> MoreTypes.canonicalizeForKey(typeVarList, interner));
  }

  @Test
  public void canonicalizeTypeLiteral_internsTypeVariablesWithoutThrowing() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<?> tl1 = TypeLiteral.get(Types.listOf(GenericBox.class.getTypeParameters()[0]));
    TypeLiteral<?> tl2 = TypeLiteral.get(Types.listOf(GenericBox.class.getTypeParameters()[0]));

    assertSame(
        MoreTypes.canonicalizeTypeLiteral(tl1, interner),
        MoreTypes.canonicalizeTypeLiteral(tl2, interner));
  }

  @Test
  public void canonicalizeTypeLiteral_preservesPrimitiveTypes() {
    BuildInterner interner = new BuildInterner();
    assertSame(
        int.class,
        MoreTypes.canonicalizeTypeLiteral(TypeLiteral.get(int.class), interner).getType());
  }

  @Test
  public void canonicalizeTypeLiteral_doesNotRewriteJakartaProvider() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<jakarta.inject.Provider<String>> first =
        new TypeLiteral<jakarta.inject.Provider<String>>() {};
    TypeLiteral<jakarta.inject.Provider<String>> second =
        new TypeLiteral<jakarta.inject.Provider<String>>() {};

    TypeLiteral<jakarta.inject.Provider<String>> canonFirst =
        MoreTypes.canonicalizeTypeLiteral(first, interner);
    assertSame(jakarta.inject.Provider.class, canonFirst.getRawType());
    assertSame(canonFirst, MoreTypes.canonicalizeTypeLiteral(second, interner));
  }

  @Test
  public void canonicalizeKey_stripsAnonymousKeySubclass() {
    BuildInterner interner = new BuildInterner();
    Key<List<String>> anonKey = new Key<List<String>>() {};
    // Intentionally construct a non-anonymous Key.class instance to compare with anonKey.
    Key<List<String>> directKey = Key.get(new TypeLiteral<List<String>>() {});

    Key<List<String>> canonical = MoreTypes.canonicalizeKey(anonKey, interner);
    assertSame(Key.class, canonical.getClass());
    assertSame(canonical, MoreTypes.canonicalizeKey(directKey, interner));
  }

  @Test
  public void canonicalizeKey_internsAttributedKeys() {
    BuildInterner interner = new BuildInterner();
    assertSame(
        MoreTypes.canonicalizeKey(new Key<List<String>>(Names.named("a")) {}, interner),
        MoreTypes.canonicalizeKey(new Key<List<String>>(Names.named("a")) {}, interner));
  }

  @Test
  public void canonicalizeKey_internsTypeOnlyMarkerKeys() {
    BuildInterner interner = new BuildInterner();
    Key<List<String>> canonical =
        MoreTypes.canonicalizeKey(new Key<List<String>>(MarkerAnn.class) {}, interner);

    assertNull(canonical.getAnnotation());
    assertSame(
        canonical, MoreTypes.canonicalizeKey(new Key<List<String>>(MarkerAnn.class) {}, interner));
  }

  @Test
  public void canonicalizeKey_internsMarkerInstanceKeysSeparatelyFromTypeOnly() {
    BuildInterner interner = new BuildInterner();
    MarkerAnn markerA = newMarkerInstance();
    MarkerAnn markerB = newMarkerInstance();
    Key<String> typeOnly = Key.get(String.class, MarkerAnn.class);
    Key<String> instanceA = Key.get(String.class, markerA);
    Key<String> instanceB = Key.get(String.class, markerB);

    Key<String> canonTypeOnly = MoreTypes.canonicalizeKey(typeOnly, interner);
    Key<String> canonInstanceA = MoreTypes.canonicalizeKey(instanceA, interner);
    Key<String> canonInstanceB = MoreTypes.canonicalizeKey(instanceB, interner);

    assertNull(canonTypeOnly.getAnnotation());
    assertSame(markerA, canonInstanceA.getAnnotation());
    assertSame(canonInstanceA, canonInstanceB);
    assertNotSame(canonTypeOnly, canonInstanceA);
  }

  @Test
  public void canonicalizeKey_preservesDistinctNonMarkerWithoutAttributesAnnotationInstances() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<List<String>> canonicalTypeLiteral =
        MoreTypes.canonicalizeForKey(new TypeLiteral<List<String>>() {}, interner);
    Key<List<String>> keyA = new Key<List<String>>(Names.named("a")) {}.withoutAttributes();
    Key<List<String>> keyB = new Key<List<String>>(Names.named("b")) {}.withoutAttributes();

    Key<List<String>> canonA = MoreTypes.canonicalizeKey(keyA, interner);
    Key<List<String>> canonB = MoreTypes.canonicalizeKey(keyB, interner);
    assertNotSame(canonA, canonB);
    assertSame(canonicalTypeLiteral, canonA.getTypeLiteral());
    assertSame(canonicalTypeLiteral, canonB.getTypeLiteral());
    assertSame(keyA.getAnnotation(), canonA.getAnnotation());
    assertSame(keyB.getAnnotation(), canonB.getAnnotation());
  }

  @Test
  public void getDependency_internsFreestandingDependenciesByCanonicalKey() {
    BuildInterner interner = new BuildInterner();
    Key<List<String>> k1 = new Key<List<String>>(Names.named("x")) {};
    Key<List<String>> k2 = new Key<List<String>>(Names.named("x")) {};

    Dependency<List<String>> dep1 = BuildInterner.getDependency(interner, k1);
    Dependency<List<String>> dep2 = BuildInterner.getDependency(interner, k2);
    assertSame(dep1, dep2);
    assertSame(dep1, MoreTypes.canonicalizeDependency(Dependency.get(k1), interner));
  }

  @Test
  public void getDependency_doesNotAliasEqualNonMarkerWithoutAttributesKeys() {
    BuildInterner interner = new BuildInterner();
    Key<String> withoutA = Key.get(String.class, Names.named("a")).withoutAttributes();
    Key<String> withoutB = Key.get(String.class, Names.named("b")).withoutAttributes();

    Dependency<String> depA = BuildInterner.getDependency(interner, withoutA);
    Dependency<String> depB = BuildInterner.getDependency(interner, withoutB);
    assertNotSame(depA, depB);
    assertSame(withoutA.getAnnotation(), depA.getKey().getAnnotation());
    assertSame(withoutB.getAnnotation(), depB.getKey().getAnnotation());
  }

  @Test
  public void canonicalizeDependency_returnsEarlyWithoutInterningNonFreestandingDependency() {
    BuildInterner interner = new BuildInterner();
    Set<InjectionPoint> ips =
        InjectionPoint.forInstanceMethodsAndFields(new TypeLiteral<GenericBox<List<String>>>() {});
    Dependency<?> fieldDep = ips.iterator().next().getDependencies().get(0);

    assertSame(fieldDep, MoreTypes.canonicalizeDependency(fieldDep, interner));
    Dependency<List<String>> subsequent =
        BuildInterner.getDependency(interner, new Key<List<String>>() {});
    assertNotSame(fieldDep.getKey(), subsequent.getKey());
  }

  @Test
  public void getElements_internsDeclaringSourceAtRepeatedCallSite() {
    List<Element> elements =
        Elements.getElements(
            Stage.DEVELOPMENT, ImmutableList.of(new HelperModule("one"), new HelperModule("two")));

    ElementSource firstSource = (ElementSource) elements.get(0).getSource();
    ElementSource secondSource = (ElementSource) elements.get(1).getSource();
    assertNotSame(firstSource, secondSource);
    assertSame(firstSource.getDeclaringSource(), secondSource.getDeclaringSource());
  }

  @Test
  public void elementsGetElements_withExplicitStackTraceSource_internsDeclaringSource() {
    List<Element> elements =
        Elements.getElements(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder()
                    .withSource(new StackTraceElement("FakeClass", "fakeMethod", "Fake.java", 42))
                    .bind(String.class)
                    .annotatedWith(Names.named("one"))
                    .toInstance("one");
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                binder()
                    .withSource(new StackTraceElement("FakeClass", "fakeMethod", "Fake.java", 42))
                    .bind(String.class)
                    .annotatedWith(Names.named("two"))
                    .toInstance("two");
              }
            });

    ElementSource firstSource = (ElementSource) elements.get(0).getSource();
    ElementSource secondSource = (ElementSource) elements.get(1).getSource();
    assertNotSame(firstSource, secondSource);
    assertSame(firstSource.getDeclaringSource(), secondSource.getDeclaringSource());
  }

  @Test
  public void elementsGetElements_stackTraceOff_internsConfigureDeclaringSource() {
    assumeTrue(InternalFlags.getIncludeStackTraceOption() == IncludeStackTraceOption.OFF);
    List<Element> elements =
        Elements.getElements(
            Stage.DEVELOPMENT, ImmutableList.of(new HelperModule("one"), new HelperModule("two")));

    ElementSource firstSource = (ElementSource) elements.get(0).getSource();
    ElementSource secondSource = (ElementSource) elements.get(1).getSource();
    assertThat(firstSource.getDeclaringSource()).isInstanceOf(StackTraceElement.class);
    assertSame(firstSource.getDeclaringSource(), secondSource.getDeclaringSource());
  }

  @Test
  public void sourceProvider_getFromClassNames_internsConfigureStackTraceElement() {
    BuildInterner interner = new BuildInterner();
    Object first =
        SourceProvider.DEFAULT_INSTANCE.getFromClassNames(
            ImmutableList.of(HelperModule.class.getName()), interner);
    Object second =
        SourceProvider.DEFAULT_INSTANCE.getFromClassNames(
            ImmutableList.of(HelperModule.class.getName()), interner);

    assertThat(first).isInstanceOf(StackTraceElement.class);
    assertSame(first, second);
  }

  @Test
  public void elementsGetElements_clearsInternerFromLeakedBinderOnSuccess() {
    AtomicReference<Binder> leakedBinder = new AtomicReference<>();
    AtomicReference<WeakReference<BuildInterner>> internerRef = new AtomicReference<>();

    List<Element> elements =
        Elements.getElements(
            new AbstractModule() {
              @Override
              protected void configure() {
                leakedBinder.set(binder());
                BuildInterner interner = BuildInterner.forBinder(binder());
                assertNotNull(interner);
                internerRef.set(new WeakReference<>(interner));
                bind(String.class).annotatedWith(Names.named("ok")).toInstance("ok");
              }
            });

    assertThat(elements).hasSize(1);
    assertNull(BuildInterner.forBinder(leakedBinder.get()));
    Asserts.awaitClear(internerRef.get());
  }

  @Test
  public void elementsGetElements_clearsInternerFromLeakedBinderOnException() {
    AtomicReference<Binder> leakedBinder = new AtomicReference<>();
    AtomicReference<WeakReference<BuildInterner>> internerRef = new AtomicReference<>();
    Module failingModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            leakedBinder.set(binder());
            BuildInterner interner = BuildInterner.forBinder(binder());
            assertNotNull(interner);
            internerRef.set(new WeakReference<>(interner));
            throw new LinkageError("boom in getElements");
          }
        };

    assertThrows(LinkageError.class, () -> Elements.getElements(failingModule));
    assertNull(BuildInterner.forBinder(leakedBinder.get()));
    Asserts.awaitClear(internerRef.get());
  }

  @Test
  public void moduleSourceInterner_permitsRestrictedBindingUnderPermittedParent() {
    Injector injector = Guice.createInjector(new PermittedPrivateModule());
    assertThat(injector.getInstance(Key.get(String.class, RestrictedAnn.class)))
        .isEqualTo("restricted-child");
  }

  @Test
  public void moduleSourceInterner_rejectsSameRestrictedChildUnderUnpermittedSibling() {
    Module permitted = new PermittedPrivateModule();
    Module unpermitted = new UnpermittedPrivateModule();

    CreationException exception =
        assertThrows(CreationException.class, () -> Guice.createInjector(permitted, unpermitted));
    assertThat(exception).hasMessageThat().contains("RestrictedBindingSource");
  }

  @Test
  public void moduleSourceInterner_preservesPermitsWhenSameWrapperReusedInOverride() {
    Module base = new WrapperModule(new HelperModule("base"));
    Module override = new WrapperModule(new PermittedRestrictedChildModule());

    Injector injector = Guice.createInjector(Modules.override(base).with(override));
    assertThat(injector.getInstance(Key.get(String.class, RestrictedAnn.class)))
        .isEqualTo("restricted-ok");
  }

  @Test
  public void moduleSourceInterner_enforcesRestrictionsWhenSameWrapperReusedWithoutPermit() {
    Module base = new WrapperModule(new HelperModule("base"));
    Module override = new WrapperModule(new UnpermittedRestrictedChildModule());
    Module overridden = Modules.override(base).with(override);

    CreationException exception =
        assertThrows(CreationException.class, () -> Guice.createInjector(overridden));
    assertThat(exception).hasMessageThat().contains("RestrictedBindingSource");
  }

  @Test
  public void modulesOverride_reusesActiveBinderBuildInterner() {
    AtomicReference<BuildInterner> baseInterner = new AtomicReference<>();
    AtomicReference<BuildInterner> overrideInterner = new AtomicReference<>();
    Module base =
        new AbstractModule() {
          @Override
          protected void configure() {
            baseInterner.set(BuildInterner.forBinder(binder()));
            bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("a"));
          }
        };
    Module override =
        new AbstractModule() {
          @Override
          protected void configure() {
            overrideInterner.set(BuildInterner.forBinder(binder()));
            bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("b"));
          }
        };

    Injector injector = Guice.createInjector(Modules.override(base).with(override));
    assertNotNull(baseInterner.get());
    assertSame(baseInterner.get(), overrideInterner.get());
    assertThat(injector.getInstance(new Key<List<String>>() {})).containsExactly("b");
  }

  @Test
  public void injectorBuildSuccess_clearsBuildInternerFromInjectorAndLeakedBinder() {
    AtomicReference<Binder> leakedBinder = new AtomicReference<>();
    AtomicReference<WeakReference<BuildInterner>> internerRef = new AtomicReference<>();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                leakedBinder.set(binder());
                BuildInterner interner = BuildInterner.forBinder(binder());
                assertNotNull(interner);
                internerRef.set(new WeakReference<>(interner));
                bind(String.class).annotatedWith(Names.named("ok")).toInstance("ok");
              }
            });

    assertNull(BuildInterner.forInjector(injector));
    assertNull(BuildInterner.forBinder(leakedBinder.get()));
    Asserts.awaitClear(internerRef.get());
    assertThat(injector.getInstance(Key.get(String.class, Names.named("ok")))).isEqualTo("ok");
  }

  @Test
  public void injectorBuildFailure_clearsInternerEvenWhenInjectorRetainedByProviderLookup() {
    AtomicReference<Binder> leakedBinder = new AtomicReference<>();
    AtomicReference<WeakReference<BuildInterner>> internerRef = new AtomicReference<>();
    AtomicReference<Provider<HelperTarget>> retainedProvider = new AtomicReference<>();
    Module failingModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            leakedBinder.set(binder());
            BuildInterner interner = BuildInterner.forBinder(binder());
            assertNotNull(interner);
            internerRef.set(new WeakReference<>(interner));
            bind(HelperTarget.class);
            retainedProvider.set(binder().getProvider(HelperTarget.class));
            bind(ServiceWithDeps.class);
          }
        };

    assertThrows(CreationException.class, () -> Guice.createInjector(failingModule));
    assertNull(BuildInterner.forBinder(leakedBinder.get()));
    Asserts.awaitClear(internerRef.get());
    assertNotNull(retainedProvider.get().get());
  }

  @Test
  public void injectorBuildFailure_clearsBuildInternerFromPrivateBindersWithoutLeaking() {
    AtomicReference<Binder> leakedRootBinder = new AtomicReference<>();
    AtomicReference<Binder> leakedPrivateBinder = new AtomicReference<>();
    AtomicReference<Provider<HelperTarget>> retainedPrivateProvider = new AtomicReference<>();
    AtomicReference<WeakReference<BuildInterner>> internerRef = new AtomicReference<>();

    Module rootModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            leakedRootBinder.set(binder());
            BuildInterner interner = BuildInterner.forBinder(binder());
            assertNotNull(interner);
            internerRef.set(new WeakReference<>(interner));
            install(
                new PrivateModule() {
                  @Override
                  protected void configure() {
                    leakedPrivateBinder.set(binder());
                    bind(HelperTarget.class);
                    retainedPrivateProvider.set(binder().getProvider(HelperTarget.class));
                    bind(ServiceWithDeps.class);
                    expose(ServiceWithDeps.class);
                  }
                });
          }
        };

    assertThrows(CreationException.class, () -> Guice.createInjector(rootModule));
    assertNull(BuildInterner.forBinder(leakedRootBinder.get()));
    assertNull(BuildInterner.forBinder(leakedPrivateBinder.get()));
    Asserts.awaitClear(internerRef.get());
    assertNotNull(retainedPrivateProvider.get().get());
  }

  @Test
  public void injectorInitializationFailure_clearsBuildInternerFromPartiallyBuiltInjector() {
    AtomicReference<Binder> leakedBinder = new AtomicReference<>();
    AtomicReference<WeakReference<BuildInterner>> internerRef = new AtomicReference<>();
    AtomicReference<Provider<?>> retainedPartialProvider = new AtomicReference<>();
    Scope capturingScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            retainedPartialProvider.set(unscoped);
            return unscoped;
          }
        };
    Module failingDuringInit =
        new AbstractModule() {
          @Override
          protected void configure() {
            leakedBinder.set(binder());
            BuildInterner interner = BuildInterner.forBinder(binder());
            assertNotNull(interner);
            internerRef.set(new WeakReference<>(interner));
            bind(HelperTarget.class).toProvider(HelperTarget::new).in(capturingScope);
            bindListener(
                Matchers.any(),
                new TypeListener() {
                  @Override
                  public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                    throw new LinkageError("boom in initialization");
                  }
                });
            bind(new TypeLiteral<GenericBox<String>>() {}).toInstance(new GenericBox<String>() {});
          }
        };

    assertThrows(Error.class, () -> Guice.createInjector(failingDuringInit));
    assertNull(BuildInterner.forBinder(leakedBinder.get()));
    Provider<?> retainedProvider = retainedPartialProvider.get();
    assertNotNull(retainedProvider);
    Asserts.awaitClear(internerRef.get());
    assertNull(
        BuildInterner.forInjector(
            ((ProviderToInternalFactoryAdapter<?>) retainedProvider).getInjector()));
    IllegalStateException exception =
        assertThrows(IllegalStateException.class, retainedProvider::get);
    assertThat(exception).hasMessageThat().contains("InjectableReference is not validated yet");
  }

  @Test
  public void binderGetProvider_byKey_dedupFreestandingDependenciesAcrossModules() {
    Key<List<String>> listKey1 = new Key<List<String>>() {};
    Key<List<String>> listKey2 = new Key<List<String>>() {};
    List<Element> elements =
        Elements.getElements(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(listKey1);
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(listKey2);
              }
            });

    ImmutableList<Dependency<?>> deps = findProviderLookupDependencies(elements, listKey1);
    assertThat(deps).hasSize(2);
    assertSame(deps.get(0), deps.get(1));
  }

  @Test
  public void binderGetProvider_byDependency_dedupFreestandingDependenciesAcrossModules() {
    Key<List<String>> listKey = new Key<List<String>>() {};
    Dependency<List<String>> dep1 = Dependency.get(new Key<List<String>>() {});
    Dependency<List<String>> dep2 = Dependency.get(new Key<List<String>>() {});
    List<Element> elements =
        Elements.getElements(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(dep1);
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(dep2);
              }
            });

    ImmutableList<Dependency<?>> deps = findProviderLookupDependencies(elements, listKey);
    assertThat(deps).hasSize(2);
    assertSame(dep1, deps.get(0));
    assertSame(dep1, deps.get(1));
  }

  @Test
  public void binderGetMembersInjector_canonicalizesTypeLiteralAcrossModules() {
    TypeLiteral<GenericBox<List<String>>> boxType = new TypeLiteral<GenericBox<List<String>>>() {};
    List<Element> elements =
        Elements.getElements(
            new AbstractModule() {
              @Override
              protected void configure() {
                assertNotNull(
                    binder().getMembersInjector(new TypeLiteral<GenericBox<List<String>>>() {}));
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                assertNotNull(
                    binder().getMembersInjector(new TypeLiteral<GenericBox<List<String>>>() {}));
              }
            });

    ImmutableList<MembersInjectorLookup<?>> lookups = findMembersInjectorLookups(elements, boxType);
    assertThat(lookups).hasSize(2);
    assertSame(TypeLiteral.class, lookups.get(0).getType().getClass());
    assertSame(lookups.get(0).getType(), lookups.get(1).getType());
  }

  @Test
  public void abstractBindingBuilder_annotatedWithClass_canonicalizesKey() {
    Key<List<String>> targetKey = new Key<List<String>>(MarkerAnn.class) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(MarkerAnn.class)
                    .toInstance(ImmutableList.of("cls"));
                binder().getProvider(new Key<List<String>>(MarkerAnn.class) {});
              }
            });

    Binding<List<String>> binding = injector.getBinding(targetKey);
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), targetKey));
    assertSame(binding.getKey(), lookupDep.getKey());
  }

  @Test
  public void abstractBindingBuilder_annotatedWithAnnotation_canonicalizesKey() {
    Key<List<String>> targetKey = new Key<List<String>>(Names.named("ann")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(Names.named("ann"))
                    .toInstance(ImmutableList.of("ann"));
                binder().getProvider(new Key<List<String>>(Names.named("ann")) {});
              }
            });

    Binding<List<String>> binding = injector.getBinding(targetKey);
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), targetKey));
    assertSame(binding.getKey(), lookupDep.getKey());
  }

  @Test
  public void constantBindingBuilder_canonicalizesConstantKey() {
    Key<Integer> targetKey = Key.get(Integer.class, Names.named("constInt"));
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindConstant().annotatedWith(Names.named("constInt")).to(42);
                binder().getProvider(Key.get(Integer.class, Names.named("constInt")));
              }
            });

    Binding<Integer> binding = injector.getBinding(targetKey);
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), targetKey));
    assertSame(binding.getKey(), lookupDep.getKey());
    assertThat(injector.getInstance(targetKey)).isEqualTo(42);
  }

  @Test
  public void exposureBuilder_annotatedWithClass_canonicalizesExposedKey() {
    Key<List<String>> targetKey = new Key<List<String>>(MarkerAnn.class) {};
    List<Element> elements =
        Elements.getElements(
            new PrivateModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(MarkerAnn.class)
                    .toInstance(ImmutableList.of("expCls"));
                expose(new TypeLiteral<List<String>>() {}).annotatedWith(MarkerAnn.class);
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(new Key<List<String>>(MarkerAnn.class) {});
              }
            });

    PrivateElements privateElements = (PrivateElements) elements.get(0);
    Key<?> exposedKey = Iterables.getOnlyElement(privateElements.getExposedKeys());
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(elements, targetKey));
    assertSame(exposedKey, lookupDep.getKey());
  }

  @Test
  public void exposureBuilder_annotatedWithAnnotation_canonicalizesExposedKey() {
    Key<List<String>> targetKey = new Key<List<String>>(Names.named("exp")) {};
    List<Element> elements =
        Elements.getElements(
            new PrivateModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(Names.named("exp"))
                    .toInstance(ImmutableList.of("expAnn"));
                expose(new TypeLiteral<List<String>>() {}).annotatedWith(Names.named("exp"));
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(new Key<List<String>>(Names.named("exp")) {});
              }
            });

    PrivateElements privateElements = (PrivateElements) elements.get(0);
    Key<?> exposedKey = Iterables.getOnlyElement(privateElements.getExposedKeys());
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(elements, targetKey));
    assertSame(exposedKey, lookupDep.getKey());
  }

  @Test
  public void bindingBuilder_toKey_canonicalizesLinkedKey() {
    Key<List<String>> targetKey = new Key<List<String>>(Names.named("tgt")) {};
    Key<List<String>> aliasKey = new Key<List<String>>(Names.named("alias")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(Names.named("tgt"))
                    .toInstance(ImmutableList.of("linked"));
                bind(aliasKey).to(new Key<List<String>>(Names.named("tgt")) {});
              }
            });

    Binding<List<String>> targetBinding = injector.getBinding(targetKey);
    LinkedKeyBinding<?> linkedBinding = (LinkedKeyBinding<?>) injector.getBinding(aliasKey);
    assertSame(targetBinding.getKey(), linkedBinding.getLinkedKey());
  }

  @Test
  public void bindingBuilder_toInstance_canonicalizesInjectionPointDependencies() {
    Key<List<String>> listKey = new Key<List<String>>() {};
    InstanceWithInjectedField target = new InstanceWithInjectedField();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("inst"));
                bind(InstanceWithInjectedField.class).toInstance(target);
              }
            });

    Binding<List<String>> listBinding = injector.getBinding(listKey);
    InstanceBinding<?> instanceBinding =
        (InstanceBinding<?>) injector.getBinding(InstanceWithInjectedField.class);
    InjectionPoint fieldIp = Iterables.getOnlyElement(instanceBinding.getInjectionPoints());
    assertSame(listBinding.getKey(), fieldIp.getDependencies().get(0).getKey());
    assertThat(target.items).containsExactly("inst");
  }

  @Test
  public void bindingBuilder_toProviderInstance_canonicalizesInjectionPointDependencies() {
    Key<List<String>> elemKey = new Key<List<String>>(Names.named("elem")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(Names.named("elem"))
                    .toInstance(ImmutableList.of("prov"));
                bind(new TypeLiteral<List<String>>() {})
                    .toProvider(new ProviderWithInjectedField());
              }
            });

    Binding<List<String>> elemBinding = injector.getBinding(elemKey);
    ProviderInstanceBinding<?> providerBinding =
        (ProviderInstanceBinding<?>) injector.getBinding(new Key<List<String>>() {});
    InjectionPoint fieldIp = Iterables.getOnlyElement(providerBinding.getInjectionPoints());
    assertSame(elemBinding.getKey(), fieldIp.getDependencies().get(0).getKey());
    assertThat(injector.getInstance(new Key<List<String>>() {})).containsExactly("prov");
  }

  @Test
  public void bindingBuilder_toProviderKey_canonicalizesProviderKey() {
    Key<List<String>> targetKey = new Key<List<String>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(StaticListProvider.class);
                bind(new TypeLiteral<List<String>>() {})
                    .toProvider(Key.get(StaticListProvider.class));
              }
            });

    Binding<StaticListProvider> providerBinding = injector.getBinding(StaticListProvider.class);
    ProviderKeyBinding<?> keyBinding = (ProviderKeyBinding<?>) injector.getBinding(targetKey);
    assertSame(providerBinding.getKey(), keyBinding.getProviderKey());
    assertThat(injector.getInstance(targetKey)).containsExactly("providerKey");
  }

  @Test
  public void bindingBuilder_toConstructor_canonicalizesDeclaringTypeAndDependencies()
      throws Exception {
    Key<GenericBox<List<String>>> boxKey = new Key<GenericBox<List<String>>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("ctor"));
                bind(new TypeLiteral<List<List<String>>>() {}).toInstance(ImmutableList.of());
                try {
                  @SuppressWarnings(
                      "unchecked") // raw Constructor<GenericBox> for GenericBox<List<String>>
                  Constructor<GenericBox<List<String>>> ctor =
                      (Constructor<GenericBox<List<String>>>)
                          (Constructor<?>) GenericBox.class.getDeclaredConstructor();
                  bind(new TypeLiteral<GenericBox<List<String>>>() {})
                      .toConstructor(ctor, new TypeLiteral<GenericBox<List<String>>>() {});
                } catch (NoSuchMethodException e) {
                  throw new AssertionError(e);
                }
              }
            });

    Binding<List<String>> listBinding = injector.getBinding(new Key<List<String>>() {});
    ConstructorBinding<GenericBox<List<String>>> ctorBinding =
        (ConstructorBinding<GenericBox<List<String>>>) injector.getBinding(boxKey);
    assertSame(
        ctorBinding.getKey().getTypeLiteral(), ctorBinding.getConstructor().getDeclaringType());
    InjectionPoint fieldIp =
        Iterables.find(
            ctorBinding.getInjectableMembers(), ip -> ip.getMember().getName().equals("value"));
    assertSame(ctorBinding.getKey().getTypeLiteral(), fieldIp.getDeclaringType());
    assertSame(listBinding.getKey(), fieldIp.getDependencies().get(0).getKey());
  }

  @Test
  public void multibinder_dedupSetKeyAndElementType() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder<List<String>> multibinder =
                    Multibinder.newSetBinder(binder(), new TypeLiteral<List<String>>() {});
                multibinder.permitDuplicates();
                multibinder.addBinding().toInstance(ImmutableList.of("a"));
              }
            },
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), new TypeLiteral<List<String>>() {})
                    .addBinding()
                    .toInstance(ImmutableList.of("b"));
              }
            });

    Binding<Set<List<String>>> setBinding = injector.getBinding(new Key<Set<List<String>>>() {});
    MultibinderBinding<?> spi = getMultibinderBinding(setBinding);
    assertNotNull(spi);
    assertTrue(spi.permitsDuplicates());
    assertSame(setBinding.getKey(), spi.getSetKey());

    ParameterizedType setType = (ParameterizedType) setBinding.getKey().getTypeLiteral().getType();
    assertSame(setType.getActualTypeArguments()[0], spi.getElementTypeLiteral().getType());
    assertThat(injector.getInstance(setBinding.getKey()))
        .containsExactly(ImmutableList.of("a"), ImmutableList.of("b"));
  }

  @Test
  public void multibinder_dedupAlternateSetKeys() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), new TypeLiteral<List<String>>() {})
                    .addBinding()
                    .toInstance(ImmutableList.of("a"));
              }
            });

    Binding<Set<List<String>>> setBinding = injector.getBinding(new Key<Set<List<String>>>() {});
    Binding<Collection<Provider<List<String>>>> collectionBinding =
        injector.getBinding(new Key<Collection<Provider<List<String>>>>() {});
    Binding<Set<? extends List<String>>> setOfExtendsBinding =
        injector.getBinding(new Key<Set<? extends List<String>>>() {});
    MultibinderBinding<?> spi = getMultibinderBinding(setBinding);

    assertSame(
        collectionBinding.getKey(),
        Iterables.find(spi.getAlternateSetKeys(), k -> k.equals(collectionBinding.getKey())));
    assertSame(
        setOfExtendsBinding.getKey(),
        Iterables.find(spi.getAlternateSetKeys(), k -> k.equals(setOfExtendsBinding.getKey())));
  }

  @Test
  public void multibinder_dedupElementDependencyWithElementProvider() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), new TypeLiteral<List<String>>() {})
                    .addBinding()
                    .toProvider(() -> {
                      throw new IllegalStateException("elem fail");
                    });
              }
            });

    Binding<Set<List<String>>> setBinding = injector.getBinding(new Key<Set<List<String>>>() {});
    Dependency<?> setDep =
        Iterables.getOnlyElement(((HasDependencies) setBinding).getDependencies());
    Collection<Provider<List<String>>> providers =
        injector.getInstance(new Key<Collection<Provider<List<String>>>>() {});
    Provider<List<String>> elemProvider = Iterables.getOnlyElement(providers);

    ProvisionException exception = assertThrows(ProvisionException.class, elemProvider::get);
    Dependency<?> provisionDep =
        findDependencySourceInMessages(exception.getErrorMessages(), setDep.getKey());
    assertSame(setDep, provisionDep);
  }

  @Test
  public void multibinder_dedupCollectionOfProvidersDependencyTypeAndAnnotation() {
    Key<List<String>> otherListKey = new Key<List<String>>(Names.named("other")) {};
    Key<Provider<List<String>>> otherProviderKey =
        new Key<Provider<List<String>>>(Names.named("other")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(otherListKey).toInstance(ImmutableList.of("other"));
                binder().getProvider(otherProviderKey);
                Multibinder.newSetBinder(binder(), new TypeLiteral<List<String>>() {})
                    .addBinding()
                    .toInstance(ImmutableList.of("a"));
              }
            });

    Binding<Provider<List<String>>> otherProviderBinding = injector.getBinding(otherProviderKey);
    Binding<Set<List<String>>> setBinding = injector.getBinding(new Key<Set<List<String>>>() {});
    Binding<Collection<Provider<List<String>>>> collectionBinding =
        injector.getBinding(new Key<Collection<Provider<List<String>>>>() {});
    MultibinderBinding<?> spi = getMultibinderBinding(setBinding);

    Dependency<?> providerDep =
        Iterables.getOnlyElement(((HasDependencies) collectionBinding).getDependencies());
    ParameterizedType providerType =
        (ParameterizedType) providerDep.getKey().getTypeLiteral().getType();
    assertSame(
        otherProviderBinding.getKey().getTypeLiteral(), providerDep.getKey().getTypeLiteral());
    assertSame(otherProviderBinding.getKey().getTypeLiteral().getType(), providerType);
    assertSame(spi.getElementTypeLiteral().getType(), providerType.getActualTypeArguments()[0]);
    assertSame(
        spi.getElements().get(0).getKey().getAnnotation(), providerDep.getKey().getAnnotation());
  }

  @Test
  public void multibinder_linkedElementSharesKeyWithTargetAndProviderLookup() {
    Key<List<String>> targetKey = new Key<List<String>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("linked"));
                Multibinder.newSetBinder(binder(), new TypeLiteral<List<String>>() {})
                    .addBinding()
                    .to(new Key<List<String>>() {});
                binder().getProvider(new Key<List<String>>() {});
              }
            });

    Binding<Set<List<String>>> setBinding = injector.getBinding(new Key<Set<List<String>>>() {});
    MultibinderBinding<?> spi = getMultibinderBinding(setBinding);
    LinkedKeyBinding<?> linkedElem =
        (LinkedKeyBinding<?>) Iterables.getOnlyElement(spi.getElements());
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), targetKey));

    assertSame(injector.getBinding(targetKey).getKey(), linkedElem.getLinkedKey());
    assertSame(linkedElem.getLinkedKey(), lookupDep.getKey());
  }

  @Test
  public void mapBinder_dedupMapDependenciesAcrossPermitDuplicatesAndAlternateKeys() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder<String, List<String>> mapBinder =
                    MapBinder.newMapBinder(
                        binder(),
                        TypeLiteral.get(String.class),
                        new TypeLiteral<List<String>>() {});
                mapBinder.permitDuplicates();
                mapBinder.addBinding("k").toInstance(ImmutableList.of("v"));
              }
            });

    Binding<Map<String, List<String>>> mapBinding =
        injector.getBinding(new Key<Map<String, List<String>>>() {});
    Binding<Map<String, Set<List<String>>>> multimapBinding =
        injector.getBinding(new Key<Map<String, Set<List<String>>>>() {});
    Binding<Map<String, Provider<List<String>>>> providerMapBinding =
        injector.getBinding(new Key<Map<String, Provider<List<String>>>>() {});
    Binding<Map<String, Set<Provider<List<String>>>>> providerMultimapBinding =
        injector.getBinding(new Key<Map<String, Set<Provider<List<String>>>>>() {});

    MapBinderBinding<?> spi = getMapBinderBinding(mapBinding);
    assertNotNull(spi);
    assertSame(mapBinding.getKey(), spi.getMapKey());
    ParameterizedType mapType = (ParameterizedType) mapBinding.getKey().getTypeLiteral().getType();
    assertSame(mapType.getActualTypeArguments()[1], spi.getValueTypeLiteral().getType());
    assertSame(
        multimapBinding.getKey(),
        Iterables.find(spi.getAlternateMapKeys(), k -> k.equals(multimapBinding.getKey())));
    assertSame(
        providerMapBinding.getKey(),
        Iterables.find(spi.getAlternateMapKeys(), k -> k.equals(providerMapBinding.getKey())));

    Dependency<?> mapDep =
        Iterables.getOnlyElement(((HasDependencies) mapBinding).getDependencies());
    Dependency<?> multimapDep =
        Iterables.getOnlyElement(((HasDependencies) multimapBinding).getDependencies());
    assertSame(mapDep, multimapDep);

    Dependency<?> providerMapDep =
        Iterables.getOnlyElement(((HasDependencies) providerMapBinding).getDependencies());
    Dependency<?> providerMultimapDep =
        Iterables.getOnlyElement(((HasDependencies) providerMultimapBinding).getDependencies());
    assertSame(providerMapDep, providerMultimapDep);
    assertThat(injector.getInstance(mapBinding.getKey()))
        .containsExactly("k", ImmutableList.of("v"));
  }

  @Test
  public void mapBinder_jakartaProviderValue_canonicalizesProviderMapEntryValueKey() {
    Key<Provider<List<String>>> otherProviderKey =
        new Key<Provider<List<String>>>(Names.named("other")) {};
    List<Element> elements =
        Elements.getElements(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(otherProviderKey);
                MapBinder.newMapBinder(
                        binder(),
                        TypeLiteral.get(String.class),
                        new TypeLiteral<jakarta.inject.Provider<List<String>>>() {})
                    .addBinding("k")
                    .toInstance(() -> ImmutableList.of("v"));
              }
            });

    Dependency<?> otherProviderLookup =
        Iterables.getOnlyElement(findProviderLookupDependencies(elements, otherProviderKey));
    ProviderMapEntry<?, ?> foundEntry = null;
    for (Element element : elements) {
      if (element instanceof ProviderInstanceBinding) {
        Object provider = ((ProviderInstanceBinding<?>) element).getUserSuppliedProvider();
        if (provider instanceof ProviderMapEntry) {
          foundEntry = (ProviderMapEntry<?, ?>) provider;
        }
      }
    }

    assertNotNull(foundEntry);
    Binding<?> entryValueBinding = null;
    for (Element element : elements) {
      if (element instanceof Binding
          && ((Binding<?>) element).getKey().equals(foundEntry.getValueKey())) {
        entryValueBinding = (Binding<?>) element;
        break;
      }
    }
    assertNotNull(entryValueBinding);
    assertSame(
        otherProviderLookup.getKey().getTypeLiteral(), foundEntry.getValueKey().getTypeLiteral());
    assertSame(entryValueBinding.getKey(), foundEntry.getValueKey());
  }

  @Test
  public void mapBinder_parameterizedJakartaProviderKey_preservesProviderKeyType() {
    jakarta.inject.Provider<String> mapKey = () -> "k";
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder<jakarta.inject.Provider<String>, Integer> mb =
                    MapBinder.newMapBinder(
                        binder(),
                        new TypeLiteral<jakarta.inject.Provider<String>>() {},
                        TypeLiteral.get(Integer.class));
                mb.permitDuplicates();
                mb.addBinding(mapKey).toInstance(42);
              }
            });

    Binding<Map<jakarta.inject.Provider<String>, Integer>> binding =
        injector.getBinding(new Key<Map<jakarta.inject.Provider<String>, Integer>>() {});
    MapBinderBinding<?> spi = getMapBinderBinding(binding);
    assertSame(jakarta.inject.Provider.class, spi.getKeyTypeLiteral().getRawType());

    Map<jakarta.inject.Provider<String>, Provider<Integer>> providerMap =
        injector.getInstance(new Key<Map<jakarta.inject.Provider<String>, Provider<Integer>>>() {});
    Map<jakarta.inject.Provider<String>, Set<Integer>> multimap =
        injector.getInstance(new Key<Map<jakarta.inject.Provider<String>, Set<Integer>>>() {});
    Map<jakarta.inject.Provider<String>, ? extends Integer> extendsMap =
        injector.getInstance(new Key<Map<jakarta.inject.Provider<String>, ? extends Integer>>() {});
    assertThat(providerMap.get(mapKey).get()).isEqualTo(42);
    assertThat(multimap.get(mapKey)).containsExactly(42);
    assertThat(extendsMap.get(mapKey)).isEqualTo(42);
  }

  @Test
  public void mapBinder_parameterizedJakartaProviderValue_preservesProviderValueType() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder<String, jakarta.inject.Provider<Integer>> mb =
                    MapBinder.newMapBinder(
                        binder(),
                        TypeLiteral.get(String.class),
                        new TypeLiteral<jakarta.inject.Provider<Integer>>() {});
                mb.permitDuplicates();
              }
            });

    Binding<Map<String, jakarta.inject.Provider<Integer>>> binding =
        injector.getBinding(new Key<Map<String, jakarta.inject.Provider<Integer>>>() {});
    MapBinderBinding<?> spi = getMapBinderBinding(binding);
    assertSame(jakarta.inject.Provider.class, spi.getValueTypeLiteral().getRawType());

    Map<String, ? extends jakarta.inject.Provider<Integer>> extendsMap =
        injector.getInstance(new Key<Map<String, ? extends jakarta.inject.Provider<Integer>>>() {});
    Map<String, Set<jakarta.inject.Provider<Integer>>> multimap =
        injector.getInstance(new Key<Map<String, Set<jakarta.inject.Provider<Integer>>>>() {});
    assertThat(extendsMap).isEmpty();
    assertThat(multimap).isEmpty();
  }

  @Test
  @SuppressWarnings("rawtypes") // Verifies raw jakarta.inject.Provider keys
  public void mapBinder_rawJakartaProviderKey_bindsWithoutClassCastException() {
    jakarta.inject.Provider mapKey = () -> "k";
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(binder(), jakarta.inject.Provider.class, Integer.class)
                    .addBinding(mapKey)
                    .toInstance(42);
              }
            });

    Binding<Map<jakarta.inject.Provider, Integer>> binding =
        injector.getBinding(new Key<Map<jakarta.inject.Provider, Integer>>() {});
    MapBinderBinding<?> spi = getMapBinderBinding(binding);
    assertSame(jakarta.inject.Provider.class, spi.getKeyTypeLiteral().getRawType());
    assertThat(injector.getInstance(binding.getKey())).containsExactly(mapKey, 42);
  }

  @Test
  @SuppressWarnings("rawtypes") // Verifies raw jakarta.inject.Provider values
  public void mapBinder_rawJakartaProviderValue_bindsWithoutClassCastException() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(binder(), String.class, jakarta.inject.Provider.class);
              }
            });

    Binding<Map<String, jakarta.inject.Provider>> binding =
        injector.getBinding(new Key<Map<String, jakarta.inject.Provider>>() {});
    MapBinderBinding<?> spi = getMapBinderBinding(binding);
    assertSame(jakarta.inject.Provider.class, spi.getValueTypeLiteral().getRawType());
    assertThat(injector.getInstance(binding.getKey())).isEmpty();
  }

  @Test
  public void optionalBinder_setDefaultAndSetBinding_dedupOptionalKeysWithoutReflection() {
    Key<List<String>> otherListKey = new Key<List<String>>(Names.named("other")) {};
    Key<Optional<List<String>>> otherJavaOptKey =
        new Key<Optional<List<String>>>(Names.named("other")) {};
    Key<com.google.common.base.Optional<List<String>>> otherGuavaOptKey =
        new Key<com.google.common.base.Optional<List<String>>>(Names.named("other")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(otherListKey).toInstance(ImmutableList.of("other"));
                bind(otherJavaOptKey).toInstance(Optional.empty());
                bind(otherGuavaOptKey).toInstance(com.google.common.base.Optional.absent());
                OptionalBinder<List<String>> opt =
                    OptionalBinder.newOptionalBinder(binder(), new TypeLiteral<List<String>>() {});
                opt.setDefault().toInstance(ImmutableList.of("default"));
                opt.setBinding().toInstance(ImmutableList.of("actual"));
              }
            });

    Binding<List<String>> otherListBinding = injector.getBinding(otherListKey);
    Binding<Optional<List<String>>> otherJavaOptBinding = injector.getBinding(otherJavaOptKey);
    Binding<com.google.common.base.Optional<List<String>>> otherGuavaOptBinding =
        injector.getBinding(otherGuavaOptKey);
    Binding<Optional<List<String>>> javaOptBinding =
        injector.getBinding(new Key<Optional<List<String>>>() {});
    Binding<com.google.common.base.Optional<List<String>>> guavaOptBinding =
        injector.getBinding(new Key<com.google.common.base.Optional<List<String>>>() {});

    OptionalBinderBinding<?> javaSpi = getOptionalBinderBinding(javaOptBinding);
    OptionalBinderBinding<?> guavaSpi = getOptionalBinderBinding(guavaOptBinding);
    assertNotNull(javaSpi);
    assertNotNull(guavaSpi);
    assertSame(javaOptBinding.getKey(), javaSpi.getKey());
    assertSame(guavaOptBinding.getKey(), guavaSpi.getKey());
    assertSame(
        otherJavaOptBinding.getKey().getTypeLiteral(), javaOptBinding.getKey().getTypeLiteral());
    assertSame(
        otherGuavaOptBinding.getKey().getTypeLiteral(), guavaOptBinding.getKey().getTypeLiteral());
    assertNotNull(javaSpi.getDefaultBinding());
    assertNotNull(javaSpi.getActualBinding());
    assertSame(
        otherListBinding.getKey().getTypeLiteral(),
        javaSpi.getDefaultBinding().getKey().getTypeLiteral());
    assertSame(
        otherListBinding.getKey().getTypeLiteral(),
        javaSpi.getActualBinding().getKey().getTypeLiteral());
    assertThat(injector.getInstance(javaOptBinding.getKey())).hasValue(ImmutableList.of("actual"));
  }

  @Test
  public void optionalBinder_providerKeys_canonicalizeTypeLiteralsAgainstIndependentBindings() {
    Key<Optional<Provider<List<String>>>> otherJavaOptProviderKey =
        new Key<Optional<Provider<List<String>>>>(Names.named("other")) {};
    Key<com.google.common.base.Optional<Provider<List<String>>>> otherGuavaOptProviderKey =
        new Key<com.google.common.base.Optional<Provider<List<String>>>>(Names.named("other")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(otherJavaOptProviderKey).toInstance(Optional.empty());
                bind(otherGuavaOptProviderKey).toInstance(com.google.common.base.Optional.absent());
                OptionalBinder.newOptionalBinder(binder(), new TypeLiteral<List<String>>() {});
              }
            });

    Binding<Optional<Provider<List<String>>>> javaOptProviderBinding =
        injector.getBinding(new Key<Optional<Provider<List<String>>>>() {});
    Binding<com.google.common.base.Optional<Provider<List<String>>>> guavaOptProviderBinding =
        injector.getBinding(new Key<com.google.common.base.Optional<Provider<List<String>>>>() {});
    assertSame(
        injector.getBinding(otherJavaOptProviderKey).getKey().getTypeLiteral(),
        javaOptProviderBinding.getKey().getTypeLiteral());
    assertSame(
        injector.getBinding(otherGuavaOptProviderKey).getKey().getTypeLiteral(),
        guavaOptProviderBinding.getKey().getTypeLiteral());
  }

  @Test
  public void optionalBinder_directBinding_dedupTargetDependencyWithBinderGetProvider() {
    Key<List<String>> listKey = new Key<List<String>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(binder(), new TypeLiteral<List<String>>() {});
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("direct"));
                binder().getProvider(new Key<List<String>>() {});
              }
            });

    Binding<Optional<List<String>>> javaOptBinding =
        injector.getBinding(new Key<Optional<List<String>>>() {});
    Dependency<?> optionalDep =
        Iterables.getOnlyElement(((HasDependencies) javaOptBinding).getDependencies());
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), listKey));

    assertSame(optionalDep, lookupDep);
    assertSame(injector.getBinding(listKey).getKey(), optionalDep.getKey());
  }

  @Test
  public void optionalBinder_directBinding_dedupProviderDependencyWithBinderGetProvider() {
    Key<Provider<List<String>>> providerKey = new Key<Provider<List<String>>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(binder(), new TypeLiteral<List<String>>() {});
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("direct"));
                binder().getProvider(new Key<Provider<List<String>>>() {});
              }
            });

    Binding<Optional<Provider<List<String>>>> optProviderBinding =
        injector.getBinding(new Key<Optional<Provider<List<String>>>>() {});
    Dependency<?> optProviderDep =
        Iterables.getOnlyElement(((HasDependencies) optProviderBinding).getDependencies());
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(
            findProviderLookupDependencies(injector.getElements(), providerKey));

    assertSame(optProviderDep, lookupDep);
  }

  @Test
  public void providerMethods_dedupProvidedKeyAndParameterDependencies() {
    Key<List<String>> inputKey = new Key<List<String>>() {};
    Key<List<String>> outKey = new Key<List<String>>(Names.named("out")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("in"));
                binder().getProvider(new Key<List<String>>() {});
              }

              @Provides
              @Named("out")
              List<String> provideFromList(List<String> input) {
                return ImmutableList.<String>builder().addAll(input).add("out").build();
              }
            });

    Binding<List<String>> outBinding = injector.getBinding(outKey);
    ProvidesMethodBinding<?> spi = getProvidesMethodBinding(outBinding);
    Dependency<?> paramDep = Iterables.getOnlyElement(spi.getDependencies());
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), inputKey));

    assertNotNull(spi);
    assertSame(outBinding.getKey(), spi.getKey());
    assertSame(injector.getBinding(inputKey).getKey(), paramDep.getKey());
    assertSame(lookupDep.getKey(), paramDep.getKey());
    assertThat(injector.getInstance(outKey)).containsExactly("in", "out").inOrder();
  }

  @Test
  public void providerMethodsModule_customScannerWithParameter_canonicalizesInputAndIp() {
    CapturingCustomScanner scanner = new CapturingCustomScanner();
    Key<List<String>> inputKey = new Key<List<String>>() {};
    Key<List<String>> originalKey = new Key<List<String>>(Names.named("orig")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("param"));
                bind(new TypeLiteral<List<String>>() {})
                    .annotatedWith(Names.named("orig"))
                    .toInstance(ImmutableList.of("orig"));
                binder().getProvider(new Key<List<String>>() {});
                binder().getProvider(new Key<List<String>>(Names.named("orig")) {});
                binder().scanModulesForAnnotatedMethods(scanner);
              }

              @CustomProvides
              @Named("orig")
              @SuppressWarnings({"UnusedMethod", "UnnecessaryQualifier"})
              // Invoked reflectively by CapturingCustomScanner.
              List<String> provideWithParam(List<String> param) {
                return param;
              }
            });

    Dependency<?> inputLookup =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), inputKey));
    Dependency<?> origLookup =
        Iterables.getOnlyElement(
            findProviderLookupDependencies(injector.getElements(), originalKey));

    assertSame(origLookup.getKey(), scanner.capturedInputKey.get());
    assertSame(
        inputLookup.getKey(),
        scanner.capturedInjectionPoint.get().getDependencies().get(0).getKey());
  }

  @Test
  public void providerMethodsModule_customScanner_canonicalizesReturnedKeyOnSpi() {
    CapturingCustomScanner scanner = new CapturingCustomScanner();
    Key<List<String>> scannedKey = new Key<List<String>>(Names.named("scanned")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("param"));
                binder().scanModulesForAnnotatedMethods(scanner);
                binder().getProvider(new Key<List<String>>(Names.named("scanned")) {});
              }

              @CustomProvides
              @SuppressWarnings("UnusedMethod") // Invoked reflectively by CapturingCustomScanner.
              ImmutableList<String> provideScanned(List<String> param) {
                return ImmutableList.<String>builder().addAll(param).add("scanned").build();
              }
            });

    Binding<List<String>> binding = injector.getBinding(scannedKey);
    ProvidesMethodBinding<?> spi = getProvidesMethodBinding(binding);
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(
            findProviderLookupDependencies(injector.getElements(), scannedKey));

    assertNotNull(spi);
    assertSame(Key.class, spi.getKey().getClass());
    assertSame(lookupDep.getKey(), spi.getKey());
    assertThat(injector.getInstance(scannedKey)).containsExactly("param", "scanned").inOrder();
  }

  @Test
  public void injectionPoint_constructorBinding_dedupDeclaringTypeAcrossConstructorAndMembers() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("v"));
                bind(new TypeLiteral<List<List<String>>>() {}).toInstance(ImmutableList.of());
                bind(new TypeLiteral<GenericBox<List<String>>>() {});
              }
            });

    ConstructorBinding<GenericBox<List<String>>> ctorBinding =
        (ConstructorBinding<GenericBox<List<String>>>)
            injector.getBinding(new Key<GenericBox<List<String>>>() {});
    TypeLiteral<GenericBox<List<String>>> bindingType = ctorBinding.getKey().getTypeLiteral();

    assertSame(bindingType, ctorBinding.getConstructor().getDeclaringType());
    assertThat(ctorBinding.getInjectableMembers()).hasSize(2);
    for (InjectionPoint memberIp : ctorBinding.getInjectableMembers()) {
      assertSame(bindingType, memberIp.getDeclaringType());
    }
  }

  @Test
  public void injectionPoint_forInstanceMethodsAndFields_stripsUncanonicalDeclaringType() {
    BuildInterner interner = new BuildInterner();
    TypeLiteral<GenericBox<List<String>>> canonical =
        MoreTypes.canonicalizeTypeLiteral(new TypeLiteral<GenericBox<List<String>>>() {}, interner);
    Set<InjectionPoint> directIps =
        Elements.forInstanceMethodsAndFields(
            GUICE_INTERNAL, new TypeLiteral<GenericBox<List<String>>>() {}, interner);

    assertThat(directIps).hasSize(2);
    for (InjectionPoint ip : directIps) {
      assertSame(canonical, ip.getDeclaringType());
    }
  }

  @Test
  public void membersInjectorStore_createWithListeners_canonicalizesInjectionPointDeps() {
    Key<List<String>> listKey = new Key<List<String>>() {};
    TypeLiteral<GenericBox<List<String>>> boxType = new TypeLiteral<GenericBox<List<String>>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("mi"));
                bind(new TypeLiteral<List<List<String>>>() {}).toInstance(ImmutableList.of());
                assertNotNull(
                    binder().getMembersInjector(new TypeLiteral<GenericBox<List<String>>>() {}));
              }
            });

    assertNotNull(injector.getMembersInjector(boxType));
    List<InjectionPoint> points = injector.getAllMembersInjectorInjectionPoints().get(boxType);
    InjectionPoint fieldIp = Iterables.find(points, ip -> ip.getMember().getName().equals("value"));

    assertSame(injector.getBinding(listKey).getKey(), fieldIp.getDependencies().get(0).getKey());
  }

  @Test
  public void injectionRequestProcessor_injectionRequest_canonicalizesMissingDepDuringBuild() {
    GenericMissingBox<String> missingBox = new GenericMissingBox<>();
    Module module =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(MissingReqCtorConsumer.class);
            requestInjection(new TypeLiteral<GenericMissingBox<String>>() {}, missingBox);
          }
        };

    CreationException exception =
        assertThrows(CreationException.class, () -> Guice.createInjector(module));
    Dependency<?> ctorDep =
        findDependencyFromDeclaringClassInMessages(
            exception.getErrorMessages(), MissingReqCtorConsumer.class);
    InjectionPoint reqIp =
        findInjectionPointFromDeclaringClassInMessages(
            exception.getErrorMessages(), GenericMissingBox.class);
    assertSame(ctorDep.getKey(), reqIp.getDependencies().get(0).getKey());
  }

  @Test
  public void injectionRequestProcessor_staticInjection_canonicalizesMissingDepDuringBuild() {
    Module module =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(MissingStaticCtorConsumer.class);
            requestStaticInjection(StaticMissingTarget.class);
          }
        };

    CreationException exception =
        assertThrows(CreationException.class, () -> Guice.createInjector(module));
    Dependency<?> ctorDep =
        findDependencyFromDeclaringClassInMessages(
            exception.getErrorMessages(), MissingStaticCtorConsumer.class);
    InjectionPoint staticIp =
        findInjectionPointFromDeclaringClassInMessages(
            exception.getErrorMessages(), StaticMissingTarget.class);
    assertSame(ctorDep.getKey(), staticIp.getDependencies().get(0).getKey());
  }

  @Test
  public void injectionRequest_canonicalizesTypeAndInjectsEndToEnd() {
    GenericBox<List<String>> box = new GenericBox<>();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("req"));
                bind(new TypeLiteral<List<List<String>>>() {}).toInstance(ImmutableList.of());
                bind(new TypeLiteral<GenericBox<List<String>>>() {});
                requestInjection(new TypeLiteral<GenericBox<List<String>>>() {}, box);
              }
            });

    Binding<?> boxBinding = injector.getBinding(new Key<GenericBox<List<String>>>() {});
    InjectionRequest<?> foundRequest = null;
    for (Element element : injector.getElements()) {
      if (element instanceof InjectionRequest) {
        foundRequest = (InjectionRequest<?>) element;
      }
    }

    assertNotNull(foundRequest);
    assertSame(boxBinding.getKey().getTypeLiteral(), foundRequest.getType());
    assertThat(box.value).containsExactly("req");
  }

  @Test
  public void internalProviderInstanceBinding_provisionFailure_usesCanonicalDependency() {
    Key<List<String>> failKey = new Key<List<String>>(Names.named("fail")) {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(new Key<List<String>>(Names.named("fail")) {});
              }

              @Provides
              @Named("fail")
              @SuppressWarnings("UnusedMethod") // Invoked by Guice provider binding.
              List<String> provideFailing() {
                throw new IllegalStateException("boom");
              }
            });

    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), failKey));
    ProviderInstanceBinding<List<String>> failBinding =
        (ProviderInstanceBinding<List<String>>) injector.getBinding(failKey);
    Provider<?> factory = (Provider<?>) failBinding.getUserSuppliedProvider();

    ProvisionException exception = assertThrows(ProvisionException.class, factory::get);
    Dependency<?> factoryDep =
        findDependencySourceInMessages(exception.getErrorMessages(), failKey);
    assertSame(lookupDep, factoryDep);
  }

  @Test
  public void injectorImpl_jitTypeLiteralBinding_canonicalizesInstance() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("jit"));
                bind(JitTypeLiteralConsumer.class);
              }
            });

    Binding<List<String>> listBinding = injector.getBinding(new Key<List<String>>() {});
    InstanceBinding<TypeLiteral<List<String>>> tlBinding =
        (InstanceBinding<TypeLiteral<List<String>>>)
            injector.getBinding(new Key<TypeLiteral<List<String>>>() {});
    JitTypeLiteralConsumer consumer = injector.getInstance(JitTypeLiteralConsumer.class);

    assertSame(listBinding.getKey().getTypeLiteral(), tlBinding.getInstance());
    assertSame(listBinding.getKey().getTypeLiteral(), consumer.typeLiteral);
  }

  @Test
  public void injectorImpl_jitMembersInjectorBinding_canonicalizesUnboundTypeLiteral() {
    AtomicReference<TypeLiteral<?>> listenerType = new AtomicReference<>();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(new TypeLiteral<List<String>>() {}).toInstance(ImmutableList.of("jitMi"));
                bindListener(
                    Matchers.any(),
                    new TypeListener() {
                      @Override
                      public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                        if (type.getRawType().equals(UnboundMembersTarget.class)) {
                          listenerType.set(type);
                        }
                      }
                    });
                bind(JitUnboundMembersConsumer.class);
              }
            });

    InstanceBinding<TypeLiteral<UnboundMembersTarget<List<String>>>> tlBinding =
        (InstanceBinding<TypeLiteral<UnboundMembersTarget<List<String>>>>)
            injector.getBinding(new Key<TypeLiteral<UnboundMembersTarget<List<String>>>>() {});
    JitUnboundMembersConsumer consumer = injector.getInstance(JitUnboundMembersConsumer.class);
    assertNotNull(listenerType.get());
    assertSame(tlBinding.getInstance(), listenerType.get());
    assertSame(tlBinding.getInstance(), consumer.typeLiteral);
    UnboundMembersTarget<List<String>> target = new UnboundMembersTarget<>();
    consumer.membersInjector.injectMembers(target);
    assertThat(target.value).containsExactly("jitMi");
  }

  @Test
  public void injectorImpl_providedByBinding_canonicalizesProviderKey() {
    Key<ProvidedServiceProvider> providerKey = Key.get(ProvidedServiceProvider.class);
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(ProvidedServiceProvider.class);
                bind(ProvidedServiceConsumer.class);
              }
            });

    ProviderKeyBinding<?> providedBinding =
        (ProviderKeyBinding<?>) injector.getBinding(ProvidedService.class);
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(
            findProviderLookupDependencies(injector.getElements(), providerKey));
    assertSame(lookupDep.getKey(), providedBinding.getProviderKey());
    assertThat(injector.getInstance(ProvidedServiceConsumer.class).service.label())
        .isEqualTo("providedBy");
  }

  @Test
  public void injectorImpl_implementedByBinding_canonicalizesLinkedKey() {
    Key<ImplementedServiceImpl> implKey = Key.get(ImplementedServiceImpl.class);
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().getProvider(ImplementedServiceImpl.class);
                bind(ImplementedServiceConsumer.class);
              }
            });

    LinkedKeyBinding<?> implBinding =
        (LinkedKeyBinding<?>) injector.getBinding(ImplementedService.class);
    Dependency<?> lookupDep =
        Iterables.getOnlyElement(findProviderLookupDependencies(injector.getElements(), implKey));
    assertSame(lookupDep.getKey(), implBinding.getLinkedKey());
    assertThat(injector.getInstance(ImplementedServiceConsumer.class).service.label())
        .isEqualTo("implementedBy");
  }

  @Test
  public void injectorImpl_jitBindingRecursive_stripsUncanonicalKeyFromTypeEncounter() {
    Key<UnboundJitService<List<String>>> otherKey =
        new Key<UnboundJitService<List<String>>>(Names.named("other")) {};
    Key<UnboundJitService<List<String>>> jitKey = new Key<UnboundJitService<List<String>>>() {};
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(otherKey).toInstance(new UnboundJitService<>());
                bindListener(
                    Matchers.any(),
                    new TypeListener() {
                      @Override
                      public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                        if (type.getRawType().equals(UnboundJitTrigger.class)) {
                          assertNotNull(
                              encounter.getProvider(new Key<UnboundJitService<List<String>>>() {}));
                        }
                      }
                    });
                bind(UnboundJitTrigger.class);
              }
            });

    Binding<UnboundJitService<List<String>>> explicitOtherBinding = injector.getBinding(otherKey);
    Binding<UnboundJitService<List<String>>> jitBinding = injector.getBinding(jitKey);
    assertSame(Key.class, jitBinding.getKey().getClass());
    assertSame(
        explicitOtherBinding.getKey().getTypeLiteral(), jitBinding.getKey().getTypeLiteral());
    assertSame(
        explicitOtherBinding.getKey().getTypeLiteral().getType(),
        jitBinding.getKey().getTypeLiteral().getType());
  }

  @Test
  public void creationException_preservesDistinctMessageInstances() {
    Module duplicateErrorModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            addError("duplicate error message");
            addError("duplicate error message");
          }
        };
    CreationException exception =
        assertThrows(CreationException.class, () -> Guice.createInjector(duplicateErrorModule));

    ImmutableList<Message> messages = ImmutableList.copyOf(exception.getErrorMessages());
    assertThat(messages).hasSize(2);
    assertNotSame(messages.get(0), messages.get(1));
  }
}
