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
import static org.junit.Assume.assumeFalse;

import com.google.inject.AbstractModule;
import com.google.inject.Binding;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.ProvisionException;
import com.google.inject.Scope;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import com.google.inject.Stage;
import com.google.inject.matcher.Matchers;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.ProvisionListener;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests {@link InternalFactoryToScopedProviderAdapter.FusedSingletonFactory}, {@link
 * SingletonScope} lazy lock cleanup, plain {@code toInstance()} short-circuiting, and {@link
 * Initializable} promotion.
 */
@RunWith(JUnit4.class)
public final class FusedSingletonFactoryTest {

  @Retention(RetentionPolicy.RUNTIME)
  @interface Nullable {}

  @Test
  public void testFusedSingleton_preAndPostInitToString_preservesSingletonSuffix() {
    AtomicInteger creations = new AtomicInteger();
    Key<String> key = Key.get(String.class, Names.named("steady"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Provides
              @Singleton
              @Named("steady")
              String provideSteady() {
                return "ok-" + creations.incrementAndGet();
              }
            });
    BindingImpl<String> binding = (BindingImpl<String>) injector.getBinding(key);
    Provider<String> provider = injector.getProvider(key);

    assertThat(binding.getInternalFactory().toString()).endsWith("[Scopes.SINGLETON]");
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(provider)
          .isInstanceOf(InternalFactoryToScopedProviderAdapter.FusedSingletonFactory.class);
      assertThat(provider.toString()).endsWith("[Scopes.SINGLETON]");
    }

    assertThat(provider.get()).isEqualTo("ok-1");
    assertThat(provider.get()).isEqualTo("ok-1");
    assertThat(creations.get()).isEqualTo(1);
    assertThat(binding.getInternalFactory().toString()).endsWith("[Scopes.SINGLETON]");
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(provider.toString()).endsWith("[Scopes.SINGLETON]");
    }
  }

  @Test
  public void testFusedSingleton_transientFailure_recoversAndCachesOnRetry() {
    AtomicBoolean failFirst = new AtomicBoolean(true);
    AtomicInteger creations = new AtomicInteger();
    Key<String> key = Key.get(String.class, Names.named("flaky"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Provides
              @Singleton
              @Named("flaky")
              String provideFlaky() {
                if (failFirst.compareAndSet(true, false)) {
                  throw new IllegalStateException("transient-singleton-boom");
                }
                return "ok-" + creations.incrementAndGet();
              }
            });
    Provider<String> provider = injector.getProvider(key);

    ProvisionException failure = assertThrows(ProvisionException.class, provider::get);
    assertThat(failure).hasMessageThat().contains("transient-singleton-boom");

    assertThat(provider.get()).isEqualTo("ok-1");
    assertThat(provider.get()).isEqualTo("ok-1");
    assertThat(creations.get()).isEqualTo(1);
  }

  static final class NullableSingletonConsumer {
    @Nullable final String nullable;

    @Inject
    NullableSingletonConsumer(@Nullable @Named("nullSing") String nullable) {
      this.nullable = nullable;
    }
  }

  static final class NonNullableSingletonConsumer {
    final String required;

    @Inject
    NonNullableSingletonConsumer(@Named("nullSing") String required) {
      this.required = required;
    }
  }

  private static Injector createNullSingletonInjector(Stage stage, AtomicInteger calls) {
    return Guice.createInjector(
        stage,
        new AbstractModule() {
          @Provides
          @Singleton
          @Named("nullSing")
          @Nullable
          String provideNull() {
            calls.incrementAndGet();
            return null;
          }
        });
  }

  @Test
  public void testFusedSingleton_nullValue_freestandingProviderReturnsNull_development() {
    assertNullFreestandingProvider(Stage.DEVELOPMENT);
  }

  @Test
  public void testFusedSingleton_nullValue_freestandingProviderReturnsNull_production() {
    assertNullFreestandingProvider(Stage.PRODUCTION);
  }

  private static void assertNullFreestandingProvider(Stage stage) {
    AtomicInteger calls = new AtomicInteger();
    Injector injector = createNullSingletonInjector(stage, calls);
    Provider<String> provider =
        injector.getProvider(Key.get(String.class, Names.named("nullSing")));

    assertThat(provider.get()).isNull();
    assertThat(provider.get()).isNull();
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  public void testFusedSingleton_nullValue_nullableInjectionReceivesNull_development() {
    assertNullNullableInjection(Stage.DEVELOPMENT);
  }

  @Test
  public void testFusedSingleton_nullValue_nullableInjectionReceivesNull_production() {
    assertNullNullableInjection(Stage.PRODUCTION);
  }

  private static void assertNullNullableInjection(Stage stage) {
    AtomicInteger calls = new AtomicInteger();
    Injector injector = createNullSingletonInjector(stage, calls);

    assertThat(injector.getInstance(NullableSingletonConsumer.class).nullable).isNull();
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  public void testFusedSingleton_nullValue_nonNullableInjectionThrows_development() {
    assertNullNonNullableInjectionThrows(Stage.DEVELOPMENT);
  }

  @Test
  public void testFusedSingleton_nullValue_nonNullableInjectionThrows_production() {
    assertNullNonNullableInjectionThrows(Stage.PRODUCTION);
  }

  private static void assertNullNonNullableInjectionThrows(Stage stage) {
    Injector injector = createNullSingletonInjector(stage, new AtomicInteger());

    ProvisionException pe =
        assertThrows(
            ProvisionException.class,
            () -> injector.getInstance(NonNullableSingletonConsumer.class));

    assertThat(pe).hasMessageThat().contains("null returned by binding");
    assertThat(pe).hasMessageThat().contains("NonNullableSingletonConsumer");
  }

  interface CycleA {
    String id();

    CycleB getB();
  }

  interface CycleB {
    String id();

    CycleA getA();
  }

  @Singleton
  static final class CycleAImpl implements CycleA {
    final CycleB b;

    @Inject
    CycleAImpl(CycleB b) {
      this.b = b;
    }

    @Override
    public String id() {
      return "A";
    }

    @Override
    public CycleB getB() {
      return b;
    }
  }

  @Singleton
  static final class CycleBImpl implements CycleB {
    final CycleA a;

    @Inject
    CycleBImpl(CycleA a) {
      this.a = a;
    }

    @Override
    public String id() {
      return "B";
    }

    @Override
    public CycleA getA() {
      return a;
    }
  }

  @Test
  public void testFusedSingleton_sameThreadCircularDependencyAndProxyResolution() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(CycleA.class).to(CycleAImpl.class);
                bind(CycleB.class).to(CycleBImpl.class);
              }
            });

    CycleA a = injector.getInstance(CycleA.class);
    assertThat(Scopes.isCircularProxy(a)).isFalse();
    assertThat(Scopes.isCircularProxy(a.getB())).isFalse();
    assertThat(Scopes.isCircularProxy(a.getB().getA())).isTrue();
    assertThat(a.getB().getA().id()).isEqualTo("A");
    // Subsequent lookups must return the real singleton, never the circular proxy.
    assertThat(injector.getProvider(CycleA.class).get()).isSameInstanceAs(a);
    assertThat(injector.getProvider(CycleB.class).get()).isSameInstanceAs(a.getB());
  }

  interface CrossThreadA {
    String tag();

    CrossThreadB getB();
  }

  interface CrossThreadB {
    String tag();

    CrossThreadA getA();
  }

  @Singleton
  static final class CrossThreadAImpl implements CrossThreadA {
    final CrossThreadB b;

    CrossThreadAImpl(CrossThreadB b) {
      this.b = b;
    }

    @Override
    public String tag() {
      return "cross-A";
    }

    @Override
    public CrossThreadB getB() {
      return b;
    }
  }

  @Singleton
  static final class CrossThreadBImpl implements CrossThreadB {
    final CrossThreadA a;

    CrossThreadBImpl(CrossThreadA a) {
      this.a = a;
    }

    @Override
    public String tag() {
      return "cross-B";
    }

    @Override
    public CrossThreadA getA() {
      return a;
    }
  }

  @Test
  public void testFusedSingleton_crossThreadCircularDependencyResolvesProxy() throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(2);
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(CrossThreadA.class).to(CrossThreadAImpl.class);
                bind(CrossThreadB.class).to(CrossThreadBImpl.class);
              }

              @Provides
              @Singleton
              CrossThreadAImpl provideA(Provider<CrossThreadB> bProvider) {
                try {
                  barrier.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new RuntimeException(e);
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
                return new CrossThreadAImpl(bProvider.get());
              }

              @Provides
              @Singleton
              CrossThreadBImpl provideB(Provider<CrossThreadA> aProvider) {
                try {
                  barrier.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new RuntimeException(e);
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
                return new CrossThreadBImpl(aProvider.get());
              }
            });

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<CrossThreadA> futureA = pool.submit(() -> injector.getInstance(CrossThreadA.class));
      Future<CrossThreadB> futureB = pool.submit(() -> injector.getInstance(CrossThreadB.class));

      CrossThreadA a = futureA.get(10, TimeUnit.SECONDS);
      CrossThreadB b = futureB.get(10, TimeUnit.SECONDS);
      assertThat(Scopes.isCircularProxy(a)).isFalse();
      assertThat(Scopes.isCircularProxy(b)).isFalse();
      assertThat(a.getB().tag()).isEqualTo("cross-B");
      assertThat(b.getA().tag()).isEqualTo("cross-A");
      assertThat(injector.getInstance(CrossThreadA.class)).isSameInstanceAs(a);
      assertThat(injector.getInstance(CrossThreadB.class)).isSameInstanceAs(b);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void testFusedSingleton_crossThreadCycleWithCircularProxiesDisabledThrows()
      throws Exception {
    CountDownLatch aEntered = new CountDownLatch(1);
    CountDownLatch bEntered = new CountDownLatch(1);
    AtomicBoolean firstA = new AtomicBoolean(true);
    AtomicBoolean firstB = new AtomicBoolean(true);
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(CrossThreadA.class).to(CrossThreadAImpl.class);
                bind(CrossThreadB.class).to(CrossThreadBImpl.class);
              }

              @Provides
              @Singleton
              CrossThreadAImpl provideA(Provider<CrossThreadB> bProvider) {
                aEntered.countDown();
                if (firstA.compareAndSet(true, false)) {
                  try {
                    assertThat(bEntered.await(10, TimeUnit.SECONDS)).isTrue();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                  }
                }
                return new CrossThreadAImpl(bProvider.get());
              }

              @Provides
              @Singleton
              CrossThreadBImpl provideB(Provider<CrossThreadA> aProvider) {
                bEntered.countDown();
                if (firstB.compareAndSet(true, false)) {
                  try {
                    assertThat(aEntered.await(10, TimeUnit.SECONDS)).isTrue();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                  }
                }
                return new CrossThreadBImpl(aProvider.get());
              }
            });

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Throwable> futureA =
          pool.submit(() -> {
            try {
              injector.getInstance(CrossThreadA.class);
              return null;
            } catch (Throwable t) {
              return t;
            }
          });
      Future<Throwable> futureB =
          pool.submit(() -> {
            try {
              injector.getInstance(CrossThreadB.class);
              return null;
            } catch (Throwable t) {
              return t;
            }
          });

      Throwable errA = futureA.get(10, TimeUnit.SECONDS);
      Throwable errB = futureB.get(10, TimeUnit.SECONDS);
      Throwable cycleErr =
          errA != null
                  && errA.getMessage() != null
                  && errA.getMessage()
                      .contains("Encountered circular dependency spanning several threads.")
              ? errA
              : errB;
      assertThat(cycleErr).isInstanceOf(ProvisionException.class);
      assertThat(cycleErr)
          .hasMessageThat()
          .contains("Encountered circular dependency spanning several threads.");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void testFusedSingleton_recursiveDifferentResult_throwsProvisionException() {
    InjectorImpl injector = (InjectorImpl) Guice.createInjector(Stage.DEVELOPMENT);
    Key<String> key = Key.get(String.class, Names.named("recursive-fused"));
    AtomicInteger depth = new AtomicInteger();
    AtomicReference<InternalFactory<String>> fusedRef = new AtomicReference<>();
    InternalFactory<String> recursiveCreator =
        new InternalFactory<String>() {
          @Override
          public String get(InternalContext context, Dependency<?> dependency, boolean linked)
              throws InternalProvisionException {
            if (depth.getAndIncrement() == 0) {
              String inner = fusedRef.get().get(context, dependency, false);
              assertThat(inner).isEqualTo("inner");
              return "outer";
            } else {
              return "inner";
            }
          }

          @Override
          MethodHandleResult makeHandle(LinkageContext context, boolean linked) {
            throw new UnsupportedOperationException();
          }
        };
    InternalFactory<String> fused =
        InternalFactoryToScopedProviderAdapter.createFusedSingleton(
            key, injector, recursiveCreator, "test-source");
    fusedRef.set(fused);
    Provider<String> fusedProvider = fused.makeProviderForKey(injector, key);

    ProvisionException fusedFailure = assertThrows(ProvisionException.class, fusedProvider::get);

    assertThat(fusedFailure)
        .hasMessageThat()
        .contains("Singleton is called recursively returning different results");
  }

  @Test
  public void testSingletonScope_recursiveDifferentResult_throwsIllegalStateException() {
    AtomicInteger directDepth = new AtomicInteger();
    AtomicReference<Provider<String>> directRef = new AtomicReference<>();
    Provider<String> directScoped =
        Scopes.SINGLETON.scope(
            Key.get(String.class, Names.named("recursive-direct")),
            () -> {
              if (directDepth.getAndIncrement() == 0) {
                assertThat(directRef.get().get()).isEqualTo("inner");
                return "outer";
              } else {
                return "inner";
              }
            });
    directRef.set(directScoped);

    IllegalStateException directFailure =
        assertThrows(IllegalStateException.class, directScoped::get);

    assertThat(directFailure)
        .hasMessageThat()
        .contains("Singleton is called recursively returning different results");
  }

  static final class MemberInjectedInstance {
    @Inject
    @Named("dep")
    String injected;

    @Override
    public String toString() {
      return "MemberInjectedInstance";
    }
  }

  static final class MemberInjectedProvider implements Provider<String> {
    @Inject
    @Named("dep")
    String injected;

    @Override
    public String get() {
      return "from-provider:" + injected;
    }

    @Override
    public String toString() {
      return "MemberInjectedProvider";
    }
  }

  @Test
  public void testInstanceBinding_plainConstant_skipsScopeWrapperWithSingletonSpiParity() {
    Key<String> plainKey = Key.get(String.class, Names.named("plain"));
    Injector plainInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("plain")).toInstance("constant-val");
              }
            });

    Binding<String> plainBinding = plainInjector.getBinding(plainKey);

    assertThat(Scopes.isSingleton(plainBinding)).isTrue();
    assertThat(((BindingImpl<String>) plainBinding).getInternalFactory())
        .isInstanceOf(ConstantFactory.class);
    assertThat(plainInjector.getInstance(plainKey)).isEqualTo("constant-val");
    assertThat(plainInjector.getProvider(plainKey).get()).isEqualTo("constant-val");
  }

  @Test
  public void testInstanceBinding_plainConstantWithProvisionListener_firesListener() {
    Key<String> plainKey = Key.get(String.class, Names.named("plain"));
    AtomicInteger plainListenerCalls = new AtomicInteger();
    Injector listenedInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("plain")).toInstance("constant-val");
                bindListener(
                    Matchers.any(),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        if (provision.getBinding().getKey().equals(plainKey)) {
                          plainListenerCalls.incrementAndGet();
                        }
                        provision.provision();
                      }
                    });
              }
            });

    assertThat(listenedInjector.getInstance(plainKey)).isEqualTo("constant-val");
    assertThat(plainListenerCalls.get()).isEqualTo(1);
  }

  @Test
  public void testInstanceBinding_memberInjectedInstance_promotesInitializableAndFiresListener() {
    MemberInjectedInstance injectedInstance = new MemberInjectedInstance();
    AtomicInteger injectedListenerCalls = new AtomicInteger();
    Injector listenedInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("dep")).toInstance("wired");
                bind(MemberInjectedInstance.class).toInstance(injectedInstance);
                bindListener(
                    Matchers.any(),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        if (provision
                            .getBinding()
                            .getKey()
                            .equals(Key.get(MemberInjectedInstance.class))) {
                          injectedListenerCalls.incrementAndGet();
                        }
                        provision.provision();
                      }
                    });
              }
            });

    assertThat(listenedInjector.getInstance(MemberInjectedInstance.class))
        .isSameInstanceAs(injectedInstance);
    assertThat(injectedInstance.injected).isEqualTo("wired");
    assertThat(injectedListenerCalls.get()).isEqualTo(1);
    assertThat(listenedInjector.getProvider(MemberInjectedInstance.class).get())
        .isSameInstanceAs(injectedInstance);
  }

  @Test
  public void
      testInstanceBinding_memberInjectedProvider_promotesInitializableAndPreservesToString() {
    Key<String> providedKey = Key.get(String.class, Names.named("provided"));
    MemberInjectedProvider injectedProvider = new MemberInjectedProvider();
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("dep")).toInstance("wired");
                bind(String.class)
                    .annotatedWith(Names.named("provided"))
                    .toProvider(injectedProvider);
              }
            });
    BindingImpl<String> providedBinding = (BindingImpl<String>) injector.getBinding(providedKey);

    assertThat(injector.getInstance(providedKey)).isEqualTo("from-provider:wired");
    assertThat(injector.getInstance(providedKey)).isEqualTo("from-provider:wired");
    assertThat(providedBinding.getInternalFactory().toString()).isEqualTo("MemberInjectedProvider");
  }

  @Singleton
  static final class ConcurrentFusedSingleton {
    final int a;
    int nonFinal;

    @Inject
    ConcurrentFusedSingleton() {
      this.a = 7;
      this.nonFinal = 42;
    }
  }

  @Test
  public void testFusedSingleton_concurrentSafePublication() throws Exception {
    Injector injector = Guice.createInjector(Stage.DEVELOPMENT);
    Provider<ConcurrentFusedSingleton> fusedProvider =
        injector.getProvider(ConcurrentFusedSingleton.class);

    List<ConcurrentFusedSingleton> results =
        runConcurrently(
            8,
            () -> {
              ConcurrentFusedSingleton seen = null;
              for (int j = 0; j < 200; j++) {
                ConcurrentFusedSingleton s = fusedProvider.get();
                assertThat(s.a).isEqualTo(7);
                assertThat(s.nonFinal).isEqualTo(42);
                seen = s;
              }
              return seen;
            });

    ConcurrentFusedSingleton expected = results.get(0);
    for (ConcurrentFusedSingleton result : results) {
      assertThat(result).isSameInstanceAs(expected);
    }
  }

  @Test
  public void testSingletonScope_concurrentLazyLockSafePublication() throws Exception {
    AtomicInteger directCreations = new AtomicInteger();
    Provider<String> directScoped =
        Scopes.SINGLETON.scope(
            Key.get(String.class, Names.named("direct")),
            () -> "direct-" + directCreations.incrementAndGet());

    List<String> results =
        runConcurrently(
            8,
            () -> {
              String seen = null;
              for (int j = 0; j < 200; j++) {
                seen = directScoped.get();
                assertThat(seen).isEqualTo("direct-1");
              }
              return seen;
            });

    assertThat(results).hasSize(8);
    assertThat(directCreations.get()).isEqualTo(1);
  }

  private static <T> List<T> runConcurrently(int threads, Callable<T> worker) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<T>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(() -> {
              start.await();
              return worker.call();
            }));
      }
      start.countDown();
      List<T> results = new ArrayList<>(threads);
      for (Future<T> future : futures) {
        results.add(future.get(10, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  static final class StaticInstanceHolder {
    private StaticInstanceHolder() {}

    @Inject
    @Named("first")
    static MemberInjectedInstance first;
  }

  @Test
  @SuppressWarnings("UnnecessaryAssignment") // resets static @Inject field between test runs
  public void testInitializer_staticInjectionClearsPendingZeroBeforeInjectAll() {
    StaticInstanceHolder.first = null;
    MemberInjectedInstance first = new MemberInjectedInstance();
    MemberInjectedInstance second = new MemberInjectedInstance();
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("dep")).toInstance("wired");
                bind(MemberInjectedInstance.class)
                    .annotatedWith(Names.named("first"))
                    .toInstance(first);
                bind(MemberInjectedInstance.class)
                    .annotatedWith(Names.named("second"))
                    .toInstance(second);
                requestStaticInjection(StaticInstanceHolder.class);
              }
            });

    assertThat(StaticInstanceHolder.first).isSameInstanceAs(first);
    assertThat(first.injected).isEqualTo("wired");
    assertThat(second.injected).isEqualTo("wired");
    assertThat(injector.getInstance(Key.get(MemberInjectedInstance.class, Names.named("second"))))
        .isSameInstanceAs(second);
  }

  @Test
  public void testFusedSingleton_childInjectorWithDisabledCircularProxiesRespectsChildOption() {
    Injector parent =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(CycleA.class).to(CycleAImpl.class);
                bind(CycleB.class).to(CycleBImpl.class);
              }
            });
    AtomicReference<Provider<CycleAImpl>> childProviderRef = new AtomicReference<>();
    parent.createChildInjector(
        new AbstractModule() {
          @Override
          protected void configure() {
            binder().disableCircularProxies();
            // Binder.getProvider() routes through LookupProcessor -> makeProviderForKey(child,
            // key),
            // exercising FusedSingletonFactory.makeNullableProvider's injector == state.injector
            // guard.
            childProviderRef.set(binder().getProvider(CycleAImpl.class));
          }
        });

    Provider<CycleAImpl> childProvider = childProviderRef.get();
    ProvisionException failure = assertThrows(ProvisionException.class, childProvider::get);
    assertThat(failure).hasMessageThat().contains("Found a circular dependency involving");
    assertThat(failure).hasMessageThat().contains("circular dependencies are disabled");

    // Parent injector still allows circular proxies for the same singleton binding.
    CycleAImpl fromParent = parent.getProvider(CycleAImpl.class).get();
    assertThat(Scopes.isCircularProxy(fromParent)).isFalse();
    assertThat(fromParent.getB().getA().id()).isEqualTo("A");
    assertThat(childProvider.get()).isSameInstanceAs(fromParent);
  }

  @Test
  public void testFusedSingleton_stageTool_preservesSingletonSpiWithoutCreatingInstance() {
    AtomicInteger creations = new AtomicInteger();
    Key<String> singletonKey = Key.get(String.class, Names.named("tool-singleton"));
    Injector injector =
        Guice.createInjector(
            Stage.TOOL,
            new AbstractModule() {
              @Provides
              @Singleton
              @Named("tool-singleton")
              String provideToolSingleton() {
                creations.incrementAndGet();
                return "never-created-in-tool";
              }
            });

    assertThat(Scopes.isSingleton(injector.getBinding(singletonKey))).isTrue();
    assertThat(creations.get()).isEqualTo(0);
  }

  @Test
  public void testInstanceBinding_stageTool_preservesSingletonSpiWithoutMemberInjection() {
    MemberInjectedInstance instance = new MemberInjectedInstance();
    Injector injector =
        Guice.createInjector(
            Stage.TOOL,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("dep")).toInstance("wired");
                bind(MemberInjectedInstance.class).toInstance(instance);
              }
            });

    assertThat(Scopes.isSingleton(injector.getBinding(MemberInjectedInstance.class))).isTrue();
    assertThat(instance.injected).isNull();
  }

  @Test
  public void testFusedSingleton_nullSingletonPostInitProvider_returnsNullAndPreservesToString() {
    AtomicInteger calls = new AtomicInteger();
    Injector injector = createNullSingletonInjector(Stage.PRODUCTION, calls);
    Key<String> key = Key.get(String.class, Names.named("nullSing"));

    Provider<String> provider = injector.getProvider(key);

    assertThat(provider.get()).isNull();
    assertThat(provider.toString()).endsWith("[Scopes.SINGLETON]");
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  public void testFusedSingleton_nonNullableAndChildProviders_preserveSingletonToString() {
    Key<String> key = Key.get(String.class, Names.named("nullSing"));
    Injector parent =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Provides
              @Singleton
              @Named("nullSing")
              String provideSlow() {
                return "v";
              }
            });
    Injector child = parent.createChildInjector();
    BindingImpl<String> binding = (BindingImpl<String>) parent.getBinding(key);
    Dependency<?> nonNullableDep =
        InjectionPoint.forConstructorOf(NonNullableSingletonConsumer.class)
            .getDependencies()
            .get(0);

    Provider<?> nonNullableProvider =
        binding.getInternalFactory().makeProvider((InjectorImpl) parent, nonNullableDep);
    Provider<String> childProvider = child.getProvider(key);

    assertThat(nonNullableProvider.toString()).endsWith("[Scopes.SINGLETON]");
    assertThat(childProvider.toString()).endsWith("[Scopes.SINGLETON]");
  }

  static final class OuterCustomConsumer {
    final String value;

    @Inject
    OuterCustomConsumer(@Named("outerCustom") String value) {
      this.value = value;
    }
  }

  @Test
  public void testFusedSingleton_foreignDependencyOwner_clearedInsideCreatorAndRestoredAfter() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    AtomicReference<Dependency<?>> observedDepInsideCreator = new AtomicReference<>();
    AtomicReference<Object> observedOwnerInsideCreator = new AtomicReference<>();
    AtomicReference<Dependency<?>> observedDepAfter = new AtomicReference<>();
    AtomicReference<Object> observedOwnerAfter = new AtomicReference<>();
    AtomicReference<InjectorImpl> injectorRef = new AtomicReference<>();

    Key<String> innerSingletonKey = Key.get(String.class, Names.named("innerSing"));
    Key<String> outerCustomKey = Key.get(String.class, Names.named("outerCustom"));
    Scope outerScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              if (key.equals(outerCustomKey)) {
                InjectorImpl impl = injectorRef.get();
                InternalContext ctx = impl.getLocalContext();
                // Trigger FusedSingletonFactory while outerScope's (dep, dependencyOwner) are set.
                String innerVal = impl.getProvider(innerSingletonKey).get();
                observedDepAfter.set(ctx.getDependency());
                observedOwnerAfter.set(ctx.getDependencyOwner());
                @SuppressWarnings("unchecked") // key equals outerCustomKey which is Key<String>
                T result = (T) innerVal;
                return result;
              } else {
                return unscoped.get();
              }
            };
          }
        };

    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(outerCustomKey).toProvider(() -> "unused").in(outerScope);
              }

              @Provides
              @Singleton
              @Named("innerSing")
              String provideInner() {
                InternalContext ctx = injectorRef.get().getLocalContext();
                observedDepInsideCreator.set(ctx.getDependency());
                observedOwnerInsideCreator.set(ctx.getDependencyOwner());
                return "inner-ok";
              }
            });
    injectorRef.set((InjectorImpl) injector);

    assertThat(injector.getInstance(OuterCustomConsumer.class).value).isEqualTo("inner-ok");
    assertThat(observedDepInsideCreator.get()).isNull();
    assertThat(observedOwnerInsideCreator.get()).isNull();
    assertThat(observedDepAfter.get()).isNotNull();
    assertThat(observedOwnerAfter.get()).isNotNull();
  }
}
