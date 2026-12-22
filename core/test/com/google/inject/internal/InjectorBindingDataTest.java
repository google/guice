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
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Binder;
import com.google.inject.Binding;
import com.google.inject.CreationException;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.PrivateModule;
import com.google.inject.Scope;
import com.google.inject.ScopeAnnotation;
import com.google.inject.Scopes;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.util.SourceProvider;
import com.google.inject.matcher.Matchers;
import com.google.inject.name.Names;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.InterceptorBinding;
import com.google.inject.spi.ModuleAnnotatedMethodScanner;
import com.google.inject.spi.ModuleAnnotatedMethodScannerBinding;
import com.google.inject.spi.ProvisionListener;
import com.google.inject.spi.ProvisionListenerBinding;
import com.google.inject.spi.ScopeBinding;
import com.google.inject.spi.TypeConverter;
import com.google.inject.spi.TypeConverterBinding;
import com.google.inject.spi.TypeEncounter;
import com.google.inject.spi.TypeListener;
import com.google.inject.spi.TypeListenerBinding;
import java.lang.annotation.Annotation;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Unit and concurrency tests for {@link InjectorBindingData} lazy storage and compaction. */
@RunWith(JUnit4.class)
public final class InjectorBindingDataTest {

  static final class DynamicInspectionResult {
    Injector capturedInjector;
    List<Binding<String>> bindingsDuringDynamicInjection;
  }

  static final class EagerBindingInspector {
    @Inject
    EagerBindingInspector(Injector injector, DynamicInspectionResult result) {
      result.capturedInjector = injector;
      result.bindingsDuringDynamicInjection =
          injector.findBindingsByType(TypeLiteral.get(String.class));
    }
  }

  static final class FailingEagerSingleton {
    @Inject
    FailingEagerSingleton() {
      throw new RuntimeException("boom");
    }
  }

  @Retention(RetentionPolicy.RUNTIME)
  @ScopeAnnotation
  @interface TestScoped {}

  @Retention(RetentionPolicy.RUNTIME)
  @interface UnusedScannerAnnotation {}

  static final class StaticInjectionTarget {
    private StaticInjectionTarget() {}

    @Inject
    static void init() {}
  }

  @Test
  public void emptyBindingData_returnsEmptyViews() {
    InjectorBindingData data = new InjectorBindingData(Optional.empty());

    assertThat(data.parent()).isEmpty();
    assertThat(data.getExplicitBindingsThisLevel()).isEmpty();
    assertThat(data.getProviderLookupsThisLevel()).isEmpty();
    assertThat(data.getStaticInjectionRequestsThisLevel()).isEmpty();
    assertThat(data.getInjectionRequestsThisLevel()).isEmpty();
    assertThat(data.getMembersInjectorLookupsThisLevel()).isEmpty();
    assertThat(data.getScopeBindingsThisLevel()).isEmpty();
    assertThat(data.getScopes()).isEmpty();
    assertThat(data.getConvertersThisLevel()).isEmpty();
    assertThat(data.getInterceptorBindings()).isEmpty();
    assertThat(data.getInterceptorBindingsThisLevel()).isEmpty();
    assertThat(data.getTypeListenerBindings()).isEmpty();
    assertThat(data.getTypeListenerBindingsThisLevel()).isEmpty();
    assertThat(data.getProvisionListenerBindings()).isEmpty();
    assertThat(data.getProvisionListenerBindingsThisLevel()).isEmpty();
    assertThat(data.getScannerBindings()).isEmpty();
    assertThat(data.getScannerBindingsThisLevel()).isEmpty();
    assertThat(data.getIndexedExplicitBindings(TypeLiteral.get(String.class))).isEmpty();
  }

  @Test
  public void explicitBindings_afterBuild_preservesOrderAndIsUnmodifiable() {
    Injector injector = Guice.createInjector(orderedBindingsModule());

    Map<Key<?>, Binding<?>> explicit = injector.getBindings();

    List<Key<?>> keys = new ArrayList<>(explicit.keySet());
    int firstIdx = keys.indexOf(Key.get(String.class, Names.named("first")));
    int intIdx = keys.indexOf(Key.get(Integer.class, Names.named("int")));
    int secondIdx = keys.indexOf(Key.get(String.class, Names.named("second")));
    int thirdIdx = keys.indexOf(Key.get(String.class, Names.named("third")));
    assertThat(firstIdx).isGreaterThan(-1);
    assertThat(firstIdx).isLessThan(intIdx);
    assertThat(intIdx).isLessThan(secondIdx);
    assertThat(secondIdx).isLessThan(thirdIdx);
    assertThrows(UnsupportedOperationException.class, explicit::clear);
  }

  @Test
  public void findBindingsByType_singleMatch_returnsUnmodifiableResult() {
    Injector injector = Guice.createInjector(orderedBindingsModule());

    List<Binding<Integer>> intBindings =
        injector.findBindingsByType(TypeLiteral.get(Integer.class));

    assertThat(intBindings).hasSize(1);
    assertThat(intBindings.get(0).getKey()).isEqualTo(Key.get(Integer.class, Names.named("int")));
    assertThrows(UnsupportedOperationException.class, intBindings::clear);
  }

  @Test
  public void findBindingsByType_multipleMatches_preservesOrderAndIsUnmodifiable() {
    Injector injector = Guice.createInjector(orderedBindingsModule());

    List<Binding<String>> stringBindings =
        injector.findBindingsByType(TypeLiteral.get(String.class));

    assertThat(stringBindings).hasSize(3);
    assertThat(stringBindings.get(0).getKey())
        .isEqualTo(Key.get(String.class, Names.named("first")));
    assertThat(stringBindings.get(1).getKey())
        .isEqualTo(Key.get(String.class, Names.named("second")));
    assertThat(stringBindings.get(2).getKey())
        .isEqualTo(Key.get(String.class, Names.named("third")));
    assertThrows(UnsupportedOperationException.class, stringBindings::clear);
  }

  @Test
  public void findBindingsByType_missingType_returnsEmptyList() {
    Injector injector = Guice.createInjector(orderedBindingsModule());

    assertThat(injector.findBindingsByType(TypeLiteral.get(Long.class))).isEmpty();
  }

  @Test
  public void findBindingsByType_stageTool_preservesOrder() {
    Injector toolInjector = Guice.createInjector(Stage.TOOL, orderedBindingsModule());

    List<Binding<String>> stringBindings =
        toolInjector.findBindingsByType(TypeLiteral.get(String.class));

    assertThat(stringBindings).hasSize(3);
    assertThat(stringBindings.get(0).getKey())
        .isEqualTo(Key.get(String.class, Names.named("first")));
    assertThat(stringBindings.get(1).getKey())
        .isEqualTo(Key.get(String.class, Names.named("second")));
    assertThat(stringBindings.get(2).getKey())
        .isEqualTo(Key.get(String.class, Names.named("third")));
  }

  @Test
  public void findBindingsByType_duringDynamicInjection_returnsAllMatchingBindings() {
    DynamicInspectionResult result = new DynamicInspectionResult();

    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("x")).toInstance("x");
                bind(String.class).annotatedWith(Names.named("y")).toInstance("y");
                bind(DynamicInspectionResult.class).toInstance(result);
                bind(EagerBindingInspector.class).asEagerSingleton();
              }
            });

    assertThat(result.bindingsDuringDynamicInjection).hasSize(2);
    assertThat(result.bindingsDuringDynamicInjection.get(0).getKey())
        .isEqualTo(Key.get(String.class, Names.named("x")));
    assertThat(result.bindingsDuringDynamicInjection.get(1).getKey())
        .isEqualTo(Key.get(String.class, Names.named("y")));
    assertThrows(UnsupportedOperationException.class, result.bindingsDuringDynamicInjection::clear);
    assertThat(injector.findBindingsByType(TypeLiteral.get(String.class))).hasSize(2);
  }

  @Test
  public void findBindingsByType_privateModule_isolatesPrivateShellBindings() {
    DynamicInspectionResult result = new DynamicInspectionResult();
    Injector parent =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(DynamicInspectionResult.class).toInstance(result);
                install(
                    new PrivateModule() {
                      @Override
                      protected void configure() {
                        bind(String.class).annotatedWith(Names.named("priv")).toInstance("p");
                        bind(EagerBindingInspector.class).asEagerSingleton();
                      }
                    });
              }
            });

    assertThat(result.bindingsDuringDynamicInjection).hasSize(1);
    assertThat(result.bindingsDuringDynamicInjection.get(0).getKey())
        .isEqualTo(Key.get(String.class, Names.named("priv")));
    assertThat(parent.findBindingsByType(TypeLiteral.get(String.class))).isEmpty();
  }

  @Test
  public void getIndexedExplicitBindings_concurrentLookupsDuringFinishBuild_areThreadSafe()
      throws Exception {
    Injector template = Guice.createInjector(orderedBindingsModule());
    InjectorBindingData templateData = ((InjectorImpl) template).getBindingData();
    InjectorBindingData data = new InjectorBindingData(Optional.empty());
    for (Binding<?> binding : templateData.getExplicitBindingsThisLevel().values()) {
      data.putBinding(binding.getKey(), (BindingImpl<?>) binding);
    }
    data.compactAfterBuild();

    int lookupThreads = 7;
    ExecutorService executor = Executors.newFixedThreadPool(lookupThreads + 1);
    CountDownLatch ready = new CountDownLatch(lookupThreads + 1);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < lookupThreads; t++) {
        futures.add(
            executor.submit(() -> {
              ready.countDown();
              assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
              for (int i = 0; i < 25; i++) {
                assertThat(data.getIndexedExplicitBindings(TypeLiteral.get(String.class)))
                    .hasSize(3);
                assertThat(data.getIndexedExplicitBindings(TypeLiteral.get(Integer.class)))
                    .hasSize(1);
              }
              return null;
            }));
      }
      futures.add(
          executor.submit(() -> {
            ready.countDown();
            assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
            data.finishBuild();
            return null;
          }));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(data.getIndexedExplicitBindings(TypeLiteral.get(String.class))).hasSize(3);
    assertThat(data.getIndexedExplicitBindings(TypeLiteral.get(Integer.class))).hasSize(1);
  }

  @Test
  public void getIndexedExplicitBindings_putBindingAfterLookup_invalidatesCachedBuildIndex() {
    Injector template = Guice.createInjector(orderedBindingsModule());
    InjectorBindingData templateData = ((InjectorImpl) template).getBindingData();
    Key<String> firstKey = Key.get(String.class, Names.named("first"));
    Key<String> secondKey = Key.get(String.class, Names.named("second"));
    InjectorBindingData data = new InjectorBindingData(Optional.empty());

    data.putBinding(firstKey, templateData.getExplicitBinding(firstKey));
    assertThat(data.getIndexedExplicitBindings(TypeLiteral.get(String.class))).hasSize(1);

    data.putBinding(secondKey, templateData.getExplicitBinding(secondKey));
    ImmutableList<Binding<?>> updated =
        data.getIndexedExplicitBindings(TypeLiteral.get(String.class));
    assertThat(updated).hasSize(2);
    assertThat(updated.get(0).getKey()).isEqualTo(firstKey);
    assertThat(updated.get(1).getKey()).isEqualTo(secondKey);
  }

  @Test
  public void
      findBindingsByType_whenDynamicInjectionThrowsCreationException_stillResolvesBindings() {
    DynamicInspectionResult result = new DynamicInspectionResult();
    AbstractModule module =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(String.class).annotatedWith(Names.named("x")).toInstance("x");
            bind(String.class).annotatedWith(Names.named("y")).toInstance("y");
            bind(DynamicInspectionResult.class).toInstance(result);
            bind(EagerBindingInspector.class).asEagerSingleton();
            bind(FailingEagerSingleton.class).asEagerSingleton();
          }
        };

    assertThrows(CreationException.class, () -> Guice.createInjector(module));
    assertThat(result.capturedInjector).isNotNull();
    List<Binding<String>> postFailure =
        result.capturedInjector.findBindingsByType(TypeLiteral.get(String.class));
    assertThat(postFailure).hasSize(2);
    assertThat(postFailure.get(0).getKey()).isEqualTo(Key.get(String.class, Names.named("x")));
    assertThat(postFailure.get(1).getKey()).isEqualTo(Key.get(String.class, Names.named("y")));
  }

  @Test
  public void findBindingsByType_concurrentLookups_areThreadSafe() throws Exception {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                for (int i = 0; i < 10; i++) {
                  bind(String.class).annotatedWith(Names.named("k" + i)).toInstance("v" + i);
                }
                bind(Integer.class).annotatedWith(Names.named("count")).toInstance(7);
              }
            });

    runConcurrently(
        8,
        () -> {
          List<Binding<String>> strings =
              injector.findBindingsByType(TypeLiteral.get(String.class));
          assertThat(strings).hasSize(10);
          List<Binding<Integer>> ints = injector.findBindingsByType(TypeLiteral.get(Integer.class));
          assertThat(ints).hasSize(1);
        });
  }

  @Test
  public void putBinding_afterCompaction_throwsIllegalStateException() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("a")).toInstance("a");
              }
            });
    InjectorBindingData data = ((InjectorImpl) injector).getBindingData();
    BindingImpl<?> existing = data.getExplicitBinding(Key.get(String.class, Names.named("a")));
    Key<String> keyB = Key.get(String.class, Names.named("b"));
    BindingImpl<String> synthetic =
        new InstanceBindingImpl<>(
            (InjectorImpl) injector,
            keyB,
            existing.getSource(),
            ConstantFactory.create("b", existing.getSource()),
            ImmutableSet.of(),
            "b");

    assertThrows(IllegalStateException.class, () -> data.putBinding(keyB, synthetic));
  }

  @Test
  public void addConverter_afterCompaction_throwsIllegalStateException() {
    InjectorBindingData data = new InjectorBindingData(Optional.empty());
    data.compactAfterBuild();

    TypeConverterBinding typeConverterBinding =
        new TypeConverterBinding(
            SourceProvider.UNKNOWN_SOURCE,
            Matchers.only(TypeLiteral.get(Integer.class)),
            (value, toType) -> Integer.valueOf(value));

    assertThrows(IllegalStateException.class, () -> data.addConverter(typeConverterBinding));
  }

  @Test
  public void getInterceptorBindings_emptyChild_inheritsParentInterceptors() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    MethodInterceptor parentInterceptor = invocation -> invocation.proceed();
    Injector parent = createInjectorWithInterceptor(parentInterceptor);
    Injector emptyChild = parent.createChildInjector();
    InjectorBindingData emptyChildData = ((InjectorImpl) emptyChild).getBindingData();

    ImmutableList<InterceptorBinding> bindings = emptyChildData.getInterceptorBindings();

    assertThat(bindings).hasSize(1);
    assertThat(bindings.get(0).getInterceptors()).containsExactly(parentInterceptor);
    assertThat(emptyChildData.getInterceptorBindingsThisLevel()).isEmpty();
  }

  @Test
  public void getInterceptorBindings_childWithInterceptor_concatenatesParentBeforeChild() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    MethodInterceptor parentInterceptor = invocation -> invocation.proceed();
    MethodInterceptor childInterceptor = invocation -> invocation.proceed();
    Injector parent = createInjectorWithInterceptor(parentInterceptor);
    Injector childWithInterceptor =
        parent.createChildInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindInterceptor(Matchers.any(), Matchers.any(), childInterceptor);
              }
            });
    InjectorBindingData childData = ((InjectorImpl) childWithInterceptor).getBindingData();

    ImmutableList<InterceptorBinding> childBindings = childData.getInterceptorBindings();

    assertThat(childBindings).hasSize(2);
    assertThat(childBindings.get(0).getInterceptors()).containsExactly(parentInterceptor);
    assertThat(childBindings.get(1).getInterceptors()).containsExactly(childInterceptor);
  }

  @Test
  public void getInterceptorBindings_concurrentLookups_areThreadSafe() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    MethodInterceptor interceptor = invocation -> invocation.proceed();
    Injector injector = createInjectorWithInterceptor(interceptor);
    InjectorBindingData data = ((InjectorImpl) injector).getBindingData();

    runConcurrently(8, () -> assertThat(data.getInterceptorBindings()).hasSize(1));
  }

  @Test
  public void getInterceptorBindings_repeatedLookups_returnsCachedSameInstance() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    MethodInterceptor interceptor = invocation -> invocation.proceed();
    Injector parent = createInjectorWithInterceptor(interceptor);
    Injector child =
        parent.createChildInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindInterceptor(Matchers.any(), Matchers.any(), invocation -> invocation.proceed());
              }
            });
    InjectorBindingData childData = ((InjectorImpl) child).getBindingData();

    ImmutableList<InterceptorBinding> first = childData.getInterceptorBindings();
    ImmutableList<InterceptorBinding> second = childData.getInterceptorBindings();

    assertThat(first).isSameInstanceAs(second);
  }

  @Test
  public void getInterceptorBindings_addInterceptorBinding_invalidatesCache() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    MethodInterceptor firstInterceptor = invocation -> invocation.proceed();
    MethodInterceptor secondInterceptor = invocation -> invocation.proceed();
    InterceptorBinding firstBinding =
        ((InjectorImpl) createInjectorWithInterceptor(firstInterceptor))
            .getBindingData()
            .getInterceptorBindingsThisLevel()
            .get(0);
    InterceptorBinding secondBinding =
        ((InjectorImpl) createInjectorWithInterceptor(secondInterceptor))
            .getBindingData()
            .getInterceptorBindingsThisLevel()
            .get(0);
    InjectorBindingData data = new InjectorBindingData(Optional.empty());

    data.addInterceptorBinding(firstBinding);
    assertThat(data.getInterceptorBindings()).containsExactly(firstBinding);

    data.addInterceptorBinding(secondBinding);
    assertThat(data.getInterceptorBindings())
        .containsExactly(firstBinding, secondBinding)
        .inOrder();
  }

  @Test
  public void getTypeListenerBindings_emptyChild_inheritsParentListeners() {
    TypeListener parentTypeListener =
        new TypeListener() {
          @Override
          public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {}
        };
    Injector parent =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), parentTypeListener);
              }
            });
    InjectorBindingData emptyChildData =
        ((InjectorImpl) parent.createChildInjector()).getBindingData();

    ImmutableList<TypeListenerBinding> inherited = emptyChildData.getTypeListenerBindings();

    assertThat(inherited).hasSize(1);
    assertThat(inherited.get(0).getListener()).isSameInstanceAs(parentTypeListener);
    assertThat(emptyChildData.getTypeListenerBindingsThisLevel()).isEmpty();
  }

  @Test
  public void getTypeListenerBindings_childWithListener_ordersParentBeforeChild() {
    TypeListener parentTypeListener =
        new TypeListener() {
          @Override
          public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {}
        };
    TypeListener childTypeListener =
        new TypeListener() {
          @Override
          public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {}
        };
    Injector parent =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), parentTypeListener);
              }
            });
    Injector childWithListeners =
        parent.createChildInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), childTypeListener);
              }
            });
    InjectorBindingData childData = ((InjectorImpl) childWithListeners).getBindingData();

    ImmutableList<TypeListenerBinding> childBindings = childData.getTypeListenerBindings();

    assertThat(childBindings).hasSize(2);
    assertThat(childBindings.get(0).getListener()).isSameInstanceAs(parentTypeListener);
    assertThat(childBindings.get(1).getListener()).isSameInstanceAs(childTypeListener);
    assertThat(childData.getTypeListenerBindingsThisLevel()).hasSize(1);
    assertThat(childData.getTypeListenerBindingsThisLevel().get(0).getListener())
        .isSameInstanceAs(childTypeListener);
  }

  @Test
  public void getProvisionListenerBindings_emptyChild_inheritsParentListeners() {
    ProvisionListener parentProvisionListener =
        new ProvisionListener() {
          @Override
          public <T> void onProvision(ProvisionInvocation<T> provision) {
            provision.provision();
          }
        };
    Injector parent =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), parentProvisionListener);
              }
            });
    InjectorBindingData emptyChildData =
        ((InjectorImpl) parent.createChildInjector()).getBindingData();

    ImmutableList<ProvisionListenerBinding> inherited =
        emptyChildData.getProvisionListenerBindings();

    assertThat(inherited).hasSize(1);
    assertThat(inherited.get(0).getListeners()).containsExactly(parentProvisionListener);
    assertThat(emptyChildData.getProvisionListenerBindingsThisLevel()).isEmpty();
  }

  @Test
  public void getProvisionListenerBindings_childWithListener_ordersParentBeforeChild() {
    ProvisionListener parentProvisionListener =
        new ProvisionListener() {
          @Override
          public <T> void onProvision(ProvisionInvocation<T> provision) {
            provision.provision();
          }
        };
    ProvisionListener childProvisionListener =
        new ProvisionListener() {
          @Override
          public <T> void onProvision(ProvisionInvocation<T> provision) {
            provision.provision();
          }
        };
    Injector parent =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), parentProvisionListener);
              }
            });
    Injector childWithListeners =
        parent.createChildInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), childProvisionListener);
              }
            });
    InjectorBindingData childData = ((InjectorImpl) childWithListeners).getBindingData();

    ImmutableList<ProvisionListenerBinding> childBindings =
        childData.getProvisionListenerBindings();

    assertThat(childBindings).hasSize(2);
    assertThat(childBindings.get(0).getListeners()).containsExactly(parentProvisionListener);
    assertThat(childBindings.get(1).getListeners()).containsExactly(childProvisionListener);
    assertThat(childData.getProvisionListenerBindingsThisLevel()).hasSize(1);
    assertThat(childData.getProvisionListenerBindingsThisLevel().get(0).getListeners())
        .containsExactly(childProvisionListener);
  }

  @Test
  public void getConverter_inheritsConverterFromParent() {
    TypeConverter parentConverter = (value, toType) -> Integer.valueOf(value);
    InjectorBindingData parent = new InjectorBindingData(Optional.empty());
    parent.addConverter(
        new TypeConverterBinding(
            SourceProvider.UNKNOWN_SOURCE,
            Matchers.only(TypeLiteral.get(Integer.class)),
            parentConverter));
    InjectorBindingData child = new InjectorBindingData(Optional.of(parent));
    Errors errors = new Errors();

    TypeConverterBinding match =
        child.getConverter(
            "42", TypeLiteral.get(Integer.class), errors, SourceProvider.UNKNOWN_SOURCE);

    assertThat(match.getTypeConverter()).isSameInstanceAs(parentConverter);
    assertThat(errors.hasErrors()).isFalse();
  }

  @Test
  public void getConverter_overlappingConvertersInChildAndParent_recordsAmbiguousError() {
    TypeConverter parentConverter = (value, toType) -> Integer.valueOf(value);
    TypeConverter childConverter = (value, toType) -> Integer.valueOf(value);
    InjectorBindingData parent = new InjectorBindingData(Optional.empty());
    parent.addConverter(
        new TypeConverterBinding(
            SourceProvider.UNKNOWN_SOURCE,
            Matchers.only(TypeLiteral.get(Integer.class)),
            parentConverter));
    InjectorBindingData child = new InjectorBindingData(Optional.of(parent));
    child.addConverter(
        new TypeConverterBinding(
            SourceProvider.UNKNOWN_SOURCE,
            Matchers.only(TypeLiteral.get(Integer.class)),
            childConverter));
    Errors errors = new Errors();

    TypeConverterBinding match =
        child.getConverter(
            "42", TypeLiteral.get(Integer.class), errors, SourceProvider.UNKNOWN_SOURCE);

    assertThat(match.getTypeConverter()).isSameInstanceAs(parentConverter);
    assertThat(errors.hasErrors()).isTrue();
    assertThat(errors.getMessages().get(0).getMessage())
        .contains("Multiple converters can convert '42'");
  }

  @Test
  public void getScopes_afterBuild_returnsPopulatedUnmodifiableMap() {
    InjectorBindingData data =
        bindingDataFor(binder -> binder.bindScope(TestScoped.class, Scopes.SINGLETON));

    Map<Class<? extends Annotation>, Scope> scopes = data.getScopes();

    assertThat(scopes).containsKey(TestScoped.class);
    assertThrows(
        UnsupportedOperationException.class, () -> scopes.put(TestScoped.class, Scopes.NO_SCOPE));
  }

  @Test
  public void getScopeBindingsThisLevel_afterBuild_returnsPopulatedUnmodifiableCollection() {
    InjectorBindingData data =
        bindingDataFor(binder -> binder.bindScope(TestScoped.class, Scopes.SINGLETON));

    Collection<ScopeBinding> scopeBindings = data.getScopeBindingsThisLevel();

    assertThat(
            scopeBindings.stream()
                .anyMatch(b ->
                    b.getAnnotationType().equals(TestScoped.class)
                        && b.getScope().equals(Scopes.SINGLETON)))
        .isTrue();
    assertThrows(UnsupportedOperationException.class, scopeBindings::clear);
  }

  @Test
  public void getProviderLookupsThisLevel_afterBuild_returnsPopulatedUnmodifiableSet() {
    InjectorBindingData data =
        bindingDataFor(binder -> {
          binder.bind(String.class).annotatedWith(Names.named("bound")).toInstance("bound");
          binder.getProvider(Key.get(String.class, Names.named("bound")));
        });

    Set<?> providerLookups = data.getProviderLookupsThisLevel();

    assertThat(providerLookups).isNotEmpty();
    assertThat(providerLookups).isSameInstanceAs(data.getProviderLookupsThisLevel());
    assertThrows(UnsupportedOperationException.class, providerLookups::clear);
  }

  @Test
  public void getStaticInjectionRequestsThisLevel_afterBuild_returnsPopulatedUnmodifiableSet() {
    InjectorBindingData data =
        bindingDataFor(binder -> binder.requestStaticInjection(StaticInjectionTarget.class));

    Set<?> staticRequests = data.getStaticInjectionRequestsThisLevel();

    assertThat(staticRequests).isNotEmpty();
    assertThat(staticRequests).isSameInstanceAs(data.getStaticInjectionRequestsThisLevel());
    assertThrows(UnsupportedOperationException.class, staticRequests::clear);
  }

  @Test
  public void getInjectionRequestsThisLevel_afterBuild_returnsPopulatedUnmodifiableSet() {
    InjectorBindingData data = bindingDataFor(binder -> binder.requestInjection(new Object()));

    Set<?> injectionRequests = data.getInjectionRequestsThisLevel();

    assertThat(injectionRequests).isNotEmpty();
    assertThat(injectionRequests).isSameInstanceAs(data.getInjectionRequestsThisLevel());
    assertThrows(UnsupportedOperationException.class, injectionRequests::clear);
  }

  @Test
  public void getMembersInjectorLookupsThisLevel_afterBuild_returnsPopulatedUnmodifiableSet() {
    InjectorBindingData data =
        bindingDataFor(binder -> {
          Object unused = binder.getMembersInjector(Object.class);
        });

    Set<?> membersLookups = data.getMembersInjectorLookupsThisLevel();

    assertThat(membersLookups).isNotEmpty();
    assertThat(membersLookups).isSameInstanceAs(data.getMembersInjectorLookupsThisLevel());
    assertThrows(UnsupportedOperationException.class, membersLookups::clear);
  }

  @Test
  public void getConvertersThisLevel_afterBuild_returnsPopulatedUnmodifiableCollection() {
    TypeConverter customConverter = (value, toType) -> Integer.valueOf(value);
    InjectorBindingData data =
        bindingDataFor(binder ->
            binder.convertToTypes(Matchers.only(TypeLiteral.get(Integer.class)), customConverter));

    Collection<TypeConverterBinding> converters =
        (Collection<TypeConverterBinding>) data.getConvertersThisLevel();

    assertThat(converters.stream().anyMatch(c -> c.getTypeConverter().equals(customConverter)))
        .isTrue();
    assertThat(converters).isSameInstanceAs(data.getConvertersThisLevel());
    assertThrows(UnsupportedOperationException.class, converters::clear);
  }

  @Test
  public void getInterceptorBindingsThisLevel_afterBuild_returnsPopulatedImmutableList() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    InjectorBindingData data =
        bindingDataFor(binder ->
            binder.bindInterceptor(
                Matchers.any(), Matchers.any(), invocation -> invocation.proceed()));

    ImmutableList<InterceptorBinding> interceptors = data.getInterceptorBindingsThisLevel();

    assertThat(interceptors).isNotEmpty();
    assertThat(interceptors).isSameInstanceAs(data.getInterceptorBindingsThisLevel());
  }

  @Test
  public void getTypeListenerBindingsThisLevel_afterBuild_returnsPopulatedImmutableList() {
    InjectorBindingData data =
        bindingDataFor(binder ->
            binder.bindListener(
                Matchers.any(),
                new TypeListener() {
                  @Override
                  public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {}
                }));

    ImmutableList<TypeListenerBinding> typeListeners = data.getTypeListenerBindingsThisLevel();

    assertThat(typeListeners).isNotEmpty();
    assertThat(typeListeners).isSameInstanceAs(data.getTypeListenerBindingsThisLevel());
  }

  @Test
  public void getProvisionListenerBindingsThisLevel_afterBuild_returnsPopulatedImmutableList() {
    InjectorBindingData data =
        bindingDataFor(binder ->
            binder.bindListener(
                Matchers.any(),
                new ProvisionListener() {
                  @Override
                  public <T> void onProvision(ProvisionInvocation<T> provision) {
                    provision.provision();
                  }
                }));

    ImmutableList<ProvisionListenerBinding> provisionListeners =
        data.getProvisionListenerBindingsThisLevel();

    assertThat(provisionListeners).isNotEmpty();
    assertThat(provisionListeners).isSameInstanceAs(data.getProvisionListenerBindingsThisLevel());
  }

  @Test
  public void getScannerBindingsThisLevel_afterBuild_returnsPopulatedImmutableList() {
    InjectorBindingData data =
        bindingDataFor(binder ->
            binder.scanModulesForAnnotatedMethods(
                new ModuleAnnotatedMethodScanner() {
                  @Override
                  public ImmutableSet<? extends Class<? extends Annotation>> annotationClasses() {
                    return ImmutableSet.of(UnusedScannerAnnotation.class);
                  }

                  @Override
                  public <T> Key<T> prepareMethod(
                      Binder binder,
                      Annotation annotation,
                      Key<T> key,
                      InjectionPoint injectionPoint) {
                    return null;
                  }
                }));

    ImmutableList<ModuleAnnotatedMethodScannerBinding> scanners =
        data.getScannerBindingsThisLevel();

    assertThat(scanners).isNotEmpty();
    assertThat(scanners).isSameInstanceAs(data.getScannerBindingsThisLevel());
  }

  private static InjectorBindingData bindingDataFor(Module module) {
    return ((InjectorImpl) Guice.createInjector(module)).getBindingData();
  }

  private static Module orderedBindingsModule() {
    return new AbstractModule() {
      @Override
      protected void configure() {
        bind(String.class).annotatedWith(Names.named("first")).toInstance("1");
        bind(Integer.class).annotatedWith(Names.named("int")).toInstance(42);
        bind(String.class).annotatedWith(Names.named("second")).toInstance("2");
        bind(String.class).annotatedWith(Names.named("third")).toInstance("0");
      }
    };
  }

  private static Injector createInjectorWithInterceptor(MethodInterceptor interceptor) {
    return Guice.createInjector(
        new AbstractModule() {
          @Override
          protected void configure() {
            bindInterceptor(Matchers.any(), Matchers.any(), interceptor);
          }
        });
  }

  private static void runConcurrently(int threads, Runnable task) throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < threads; t++) {
        futures.add(
            executor.submit(() -> {
              ready.countDown();
              assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
              task.run();
              return null;
            }));
      }
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      for (Future<?> f : futures) {
        f.get(10, TimeUnit.SECONDS);
      }
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }
}
