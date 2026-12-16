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
import static com.google.inject.Asserts.awaitClear;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.inject.AbstractModule;
import com.google.inject.Binding;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.Stage;
import com.google.inject.matcher.Matcher;
import com.google.inject.matcher.Matchers;
import com.google.inject.name.Names;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.ProvisionListener;
import com.google.inject.spi.ProvisionListenerBinding;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit tests for {@link ProvisionListenerCallbackStore} and {@link ProvisionListenerStackCallback}.
 */
@RunWith(JUnit4.class)
public final class ProvisionListenerCallbackStoreTest {

  private static final class SampleValue {}

  private static final class OtherSampleValue {}

  static final class ConcurrentJitA {}

  static final class ConcurrentJitB {}

  static final class ConcurrentJitC {}

  @Test
  public void emptyStore_get_returnsNull() {
    ProvisionListenerCallbackStore store = new ProvisionListenerCallbackStore(ImmutableList.of());
    Binding<SampleValue> binding = sampleValueBinding();

    assertThat(store.get(binding)).isNull();
  }

  @Test
  public void emptyStore_get_doesNotRetainLookedUpBinding() {
    ProvisionListenerCallbackStore store = new ProvisionListenerCallbackStore(ImmutableList.of());

    WeakReference<Binding<SampleValue>> bindingRef =
        lookupTemporaryBinding(store, /* expectCallback= */ false);

    try {
      awaitClear(bindingRef);
    } finally {
      Reference.reachabilityFence(store);
    }
  }

  @Test
  public void nonEmptyStore_get_doesNotRetainLookedUpBinding() {
    ProvisionListener noop = ProvisionListener.ProvisionInvocation::provision;
    ProvisionListenerCallbackStore store = createStore(Matchers.any(), noop);

    WeakReference<Binding<SampleValue>> bindingRef =
        lookupTemporaryBinding(store, /* expectCallback= */ true);

    try {
      awaitClear(bindingRef);
    } finally {
      Reference.reachabilityFence(store);
    }
  }

  @Test
  public void get_nonMatchingBinding_returnsNull() {
    ProvisionListenerCallbackStore store =
        createStore(
            matchRawType(OtherSampleValue.class), ProvisionListener.ProvisionInvocation::provision);
    Binding<SampleValue> binding = sampleValueBinding();

    assertThat(store.get(binding)).isNull();
  }

  @Test
  public void remove_returnsFalseEvenAfterLookup() {
    ProvisionListener noop = ProvisionListener.ProvisionInvocation::provision;
    ProvisionListenerCallbackStore store = createStore(Matchers.any(), noop);
    Binding<SampleValue> binding = sampleValueBinding();
    assertThat(store.get(binding)).isNotNull();

    assertThat(store.remove(binding)).isFalse();
  }

  @Test
  public void get_skipsUnannotatedInjectorBinding() {
    List<String> calls = new ArrayList<>();
    ProvisionListenerCallbackStore store =
        createStore(Matchers.any(), recordingListener("L", calls));
    Binding<Injector> binding = extractBinding(internalBindingsModule(), Key.get(Injector.class));

    assertThat(store.get(binding)).isNull();
  }

  @Test
  public void get_skipsUnannotatedStageBinding() {
    List<String> calls = new ArrayList<>();
    ProvisionListenerCallbackStore store =
        createStore(Matchers.any(), recordingListener("L", calls));
    Binding<Stage> binding = extractBinding(internalBindingsModule(), Key.get(Stage.class));

    assertThat(store.get(binding)).isNull();
  }

  @Test
  public void get_skipsUnannotatedLoggerBinding() {
    List<String> calls = new ArrayList<>();
    ProvisionListenerCallbackStore store =
        createStore(Matchers.any(), recordingListener("L", calls));
    Binding<Logger> binding = extractBinding(internalBindingsModule(), Key.get(Logger.class));

    assertThat(store.get(binding)).isNull();
  }

  @Test
  public void get_notifiesAnnotatedLoggerBinding() throws Exception {
    List<String> calls = new ArrayList<>();
    ProvisionListenerCallbackStore store =
        createStore(Matchers.any(), recordingListener("L", calls));
    Binding<Logger> binding =
        extractBinding(internalBindingsModule(), Key.get(Logger.class, Names.named("custom")));
    Logger expected = Logger.getAnonymousLogger();

    ProvisionListenerStackCallback<Logger> callback = store.get(binding);

    assertThat(callback).isNotNull();
    assertThat(invoke(callback, expected)).isSameInstanceAs(expected);
    assertThat(calls).containsExactly("L");
  }

  @Test
  public void get_singleMatchingBinding_deduplicatesListenersInOrder() throws Exception {
    List<String> calls = new ArrayList<>();
    ProvisionListener l1 = recordingListener("L1", calls);
    ProvisionListener l2 = recordingListener("L2", calls);
    ProvisionListenerCallbackStore store = createStore(Matchers.any(), l1, l2, l1);
    Binding<SampleValue> binding = sampleValueBinding();
    SampleValue expectedSample = new SampleValue();

    ProvisionListenerStackCallback<SampleValue> callback = store.get(binding);

    assertThat(callback).isNotNull();
    assertThat(invoke(callback, expectedSample)).isSameInstanceAs(expectedSample);
    assertThat(calls).containsExactly("L1", "L2").inOrder();
  }

  @Test
  public void get_multipleMatchingBindings_mergesAndDeduplicatesListenersInOrder()
      throws Exception {
    List<String> calls = new ArrayList<>();
    ProvisionListener l1 = recordingListener("L1", calls);
    ProvisionListener l2 = recordingListener("L2", calls);
    ProvisionListener l3 = recordingListener("L3", calls);
    List<ProvisionListenerBinding> listenerBindings =
        extractListenerBindings(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), l1, l2, l1);
                bindListener(matchRawType(OtherSampleValue.class), l2, l3);
              }
            });
    ProvisionListenerCallbackStore store = new ProvisionListenerCallbackStore(listenerBindings);
    Binding<OtherSampleValue> binding =
        extractBinding(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(OtherSampleValue.class).toInstance(new OtherSampleValue());
              }
            },
            Key.get(OtherSampleValue.class));
    OtherSampleValue expectedOther = new OtherSampleValue();

    ProvisionListenerStackCallback<OtherSampleValue> callback = store.get(binding);

    assertThat(callback).isNotNull();
    assertThat(invoke(callback, expectedOther)).isSameInstanceAs(expectedOther);
    assertThat(calls).containsExactly("L1", "L2", "L3").inOrder();
  }

  @Test
  public void get_matchingEmptyListenerBinding_evaluatesMatcherWithoutAffectingListeners()
      throws Exception {
    List<String> calls = new ArrayList<>();
    ProvisionListener l1 = recordingListener("L1", calls);
    ProvisionListener l2 = recordingListener("L2", calls);
    AtomicInteger emptyMatcherChecks = new AtomicInteger();
    List<ProvisionListenerBinding> listenerBindings =
        extractListenerBindings(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(
                    (Matcher<Binding<?>>)
                        binding -> {
                          emptyMatcherChecks.incrementAndGet();
                          return true;
                        });
                bindListener(Matchers.any(), l1, l2, l1);
              }
            });
    ProvisionListenerCallbackStore store = new ProvisionListenerCallbackStore(listenerBindings);
    Binding<SampleValue> binding = sampleValueBinding();
    SampleValue expectedSample = new SampleValue();

    ProvisionListenerStackCallback<SampleValue> callback = store.get(binding);

    assertThat(callback).isNotNull();
    assertThat(invoke(callback, expectedSample)).isSameInstanceAs(expectedSample);
    assertThat(calls).containsExactly("L1", "L2").inOrder();
    assertThat(emptyMatcherChecks.get()).isEqualTo(1);
  }

  @Test
  public void get_emptyListenerBindingOnly_returnsNull() {
    ProvisionListenerCallbackStore store = createStore(Matchers.any());
    Binding<SampleValue> binding = sampleValueBinding();

    assertThat(store.get(binding)).isNull();
  }

  @Test
  public void fromDeduplicated_emptyArray_throwsIllegalArgumentException() {
    Binding<SampleValue> binding = sampleValueBinding();

    assertThrows(
        IllegalArgumentException.class,
        () -> ProvisionListenerStackCallback.fromDeduplicated(binding, new ProvisionListener[0]));
  }

  @Test
  public void get_concurrentLookupsAndJitProvisions_areThreadSafe() throws Exception {
    AtomicInteger l1Count = new AtomicInteger();
    AtomicInteger l2Count = new AtomicInteger();
    ProvisionListener l1 =
        new ProvisionListener() {
          @Override
          public <T> void onProvision(ProvisionInvocation<T> provision) {
            l1Count.incrementAndGet();
            provision.provision();
          }
        };
    ProvisionListener l2 =
        new ProvisionListener() {
          @Override
          public <T> void onProvision(ProvisionInvocation<T> provision) {
            l2Count.incrementAndGet();
            provision.provision();
          }
        };

    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(Matchers.any(), l1, l1);
                bindListener(Matchers.any(), l1, l2);
              }
            });

    int threads = 8;
    int iterations = 100;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Void>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                (Callable<Void>)
                    () -> {
                      start.await();
                      for (int j = 0; j < iterations; j++) {
                        assertThat(injector.getInstance(ConcurrentJitA.class)).isNotNull();
                        assertThat(injector.getInstance(ConcurrentJitB.class)).isNotNull();
                        assertThat(injector.getInstance(ConcurrentJitC.class)).isNotNull();
                      }
                      return null;
                    }));
      }
      start.countDown();
      for (Future<Void> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    int expected = threads * iterations * 3;
    assertThat(l1Count.get()).isEqualTo(expected);
    assertThat(l2Count.get()).isEqualTo(expected);
  }

  private static ProvisionListenerCallbackStore createStore(
      Matcher<? super Binding<?>> bindingMatcher, ProvisionListener... listeners) {
    return new ProvisionListenerCallbackStore(
        extractListenerBindings(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindListener(bindingMatcher, listeners);
              }
            }));
  }

  private static Binding<SampleValue> sampleValueBinding() {
    return extractBinding(
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(SampleValue.class).toInstance(new SampleValue());
          }
        },
        Key.get(SampleValue.class));
  }

  private static Module internalBindingsModule() {
    return new AbstractModule() {
      @Override
      protected void configure() {
        bind(Injector.class).toProvider(() -> null);
        bind(Stage.class).toInstance(Stage.DEVELOPMENT);
        bind(Logger.class).toInstance(Logger.getAnonymousLogger());
        bind(Logger.class)
            .annotatedWith(Names.named("custom"))
            .toInstance(Logger.getAnonymousLogger());
      }
    };
  }

  private static Matcher<Binding<?>> matchRawType(Class<?> rawType) {
    return binding -> binding.getKey().getTypeLiteral().getRawType().equals(rawType);
  }

  private static List<ProvisionListenerBinding> extractListenerBindings(Module module) {
    List<ProvisionListenerBinding> result = new ArrayList<>();
    for (Element element : Elements.getElements(module)) {
      if (element instanceof ProvisionListenerBinding) {
        result.add((ProvisionListenerBinding) element);
      }
    }
    return result;
  }

  @SuppressWarnings("unchecked") // caller provides Key<T> matching the matched Binding<T>
  private static <T> Binding<T> extractBinding(Module module, Key<T> key) {
    for (Element element : Elements.getElements(module)) {
      if (element instanceof Binding) {
        Binding<?> binding = (Binding<?>) element;
        if (binding.getKey().equals(key)) {
          return (Binding<T>) binding;
        }
      }
    }
    throw new AssertionError("No binding found for " + key);
  }

  private static ProvisionListener recordingListener(String tag, List<String> log) {
    return new ProvisionListener() {
      @Override
      public <T> void onProvision(ProvisionInvocation<T> provision) {
        log.add(tag);
        provision.provision();
      }
    };
  }

  private static <T> T invoke(ProvisionListenerStackCallback<T> callback, T value)
      throws InternalProvisionException {
    return callback.provision(null, Dependency.get(Key.get(Object.class)), (ctx, dep) -> value);
  }

  private static WeakReference<Binding<SampleValue>> lookupTemporaryBinding(
      ProvisionListenerCallbackStore store, boolean expectCallback) {
    Binding<SampleValue> transientBinding = sampleValueBinding();
    ProvisionListenerStackCallback<SampleValue> callback = store.get(transientBinding);
    if (expectCallback) {
      assertThat(callback).isNotNull();
    } else {
      assertThat(callback).isNull();
    }
    return new WeakReference<>(transientBinding);
  }
}
