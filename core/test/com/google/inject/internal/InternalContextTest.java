/*
 * Copyright (C) 2024 Google Inc.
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
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeFalse;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.ProvisionException;
import com.google.inject.Scope;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import com.google.inject.Stage;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.InjectionPoint;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class InternalContextTest {
  private static final Dependency<String> DEP = Dependency.get(Key.get(String.class));
  private static final Dependency<Runnable> PROXYABLE_DEP = Dependency.get(Key.get(Runnable.class));

  @Test
  public void testWithoutProxySupport_throwsBecauseWeCannotProxy()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(1, PROXYABLE_DEP);
    InternalProvisionException ipe =
        assertThrows(
            InternalProvisionException.class, () -> context.tryStartConstruction(1, PROXYABLE_DEP));
    assertThat(ipe.toProvisionException())
        .hasMessageThat()
        .contains("circular dependencies are disabled");
  }

  @Test
  public void testWithoutProxySupport_freshContext_isEmptyAndGetReturnsMinusOne() {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    assertThat(context.isEmpty()).isTrue();
    assertThat(context.get(10)).isEqualTo(-1);
  }

  @Test
  public void testWithoutProxySupport_emptyRemove_throwsIllegalStateException() {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    assertThrows(IllegalStateException.class, () -> context.remove(10));
  }

  @Test
  public void testWithoutProxySupport_emptyFinishConstruction_throwsIllegalStateException() {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    assertThrows(IllegalStateException.class, () -> context.finishConstruction(10, null));
  }

  @Test
  public void testWithoutProxySupport_zeroFactoryId_throwsIllegalArgumentException() {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    assertThrows(IllegalArgumentException.class, () -> context.tryStartConstruction(0, DEP));
  }

  @Test
  public void testWithoutProxySupport_inlineDepthOneToFour_staysInlineWithoutTableAllocation()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);

    context.tryStartConstruction(10, DEP);
    context.tryStartConstruction(20, DEP);
    context.tryStartConstruction(30, DEP);
    context.tryStartConstruction(40, DEP);

    assertThat(context.isEmpty()).isFalse();
    assertThat(context.get(10)).isEqualTo(-1);
    assertThat(context.get(40)).isEqualTo(-1);
  }

  @Test
  public void testWithoutProxySupport_inlineSlots_detectCycleAtEverySlot()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);

    context.tryStartConstruction(10, DEP);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(10, DEP));
    context.tryStartConstruction(20, DEP);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(20, DEP));
    context.tryStartConstruction(30, DEP);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(30, DEP));
    context.tryStartConstruction(40, DEP);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(40, DEP));
  }

  @Test
  public void testWithoutProxySupport_inlineUnknownIdFinish_throwsIllegalStateException()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);

    context.tryStartConstruction(10, DEP);
    assertThrows(IllegalStateException.class, () -> context.finishConstruction(99, null));

    context.tryStartConstruction(20, DEP);
    context.tryStartConstruction(30, DEP);
    context.tryStartConstruction(40, DEP);
    assertThrows(IllegalStateException.class, () -> context.finishConstruction(99, null));
  }

  @Test
  public void testWithoutProxySupport_depthFive_spillsInlineIdsToTableAndDetectsCycles()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(10, DEP);
    context.tryStartConstruction(20, DEP);
    context.tryStartConstruction(30, DEP);
    context.tryStartConstruction(40, DEP);

    context.tryStartConstruction(50, DEP);

    assertThat(context.get(10)).isAtLeast(0);
    assertThat(context.get(50)).isAtLeast(0);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(10, DEP));
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(50, DEP));
  }

  @Test
  public void testWithoutProxySupport_unwindSpilledToEmpty_returnsToInlineMode()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(10, DEP);
    context.tryStartConstruction(20, DEP);
    context.tryStartConstruction(30, DEP);
    context.tryStartConstruction(40, DEP);
    context.tryStartConstruction(50, DEP);

    context.finishConstruction(50, null);
    context.finishConstruction(40, null);
    context.finishConstruction(30, null);
    context.finishConstruction(20, null);
    context.finishConstruction(10, null);

    assertThat(context.isEmpty()).isTrue();
    assertThat(context.get(10)).isEqualTo(-1);

    // Re-entering depths 1..4 stays in inline mode without touching the previously allocated table.
    context.tryStartConstruction(1, DEP);
    context.tryStartConstruction(2, DEP);
    context.tryStartConstruction(3, DEP);
    context.tryStartConstruction(4, DEP);
    assertThat(context.get(1)).isEqualTo(-1);
  }

  @Test
  public void testWithoutProxySupport_reSpillAfterUnwindingToEmpty_preservesIdsAndDetectsCycles()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    for (int id = 10; id <= 50; id += 10) {
      context.tryStartConstruction(id, DEP);
    }
    for (int id = 50; id >= 10; id -= 10) {
      context.finishConstruction(id, null);
    }
    assertThat(context.isEmpty()).isTrue();

    // Re-spill with pre-existing table after returning to inline mode.
    for (int id = 101; id <= 105; id++) {
      context.tryStartConstruction(id, DEP);
    }
    for (int id = 101; id <= 105; id++) {
      int activeId = id;
      assertThat(context.get(activeId)).isAtLeast(0);
      assertThrows(
          InternalProvisionException.class, () -> context.tryStartConstruction(activeId, DEP));
    }
    for (int id = 105; id >= 101; id--) {
      context.finishConstruction(id, null);
    }
    assertThat(context.isEmpty()).isTrue();
  }

  @Test
  public void testWithoutProxySupport_afterMiddleRemoval_detectsRemainingCycles()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(1, DEP);
    context.tryStartConstruction(2, DEP);
    context.tryStartConstruction(3, DEP);
    context.tryStartConstruction(4, DEP);

    // Removing middle slots shifts later inline IDs left while preserving cycle detection.
    context.finishConstruction(2, null);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(1, DEP));
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(3, DEP));
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(4, DEP));

    // Removed ID may be re-entered and then still triggers a cycle while active.
    context.tryStartConstruction(2, DEP);
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(2, DEP));

    context.finishConstruction(2, null);
    context.finishConstruction(3, null);
    context.finishConstruction(4, null);
    context.finishConstruction(1, null);
    assertThat(context.isEmpty()).isTrue();
  }

  @Test
  public void testWithoutProxySupport_inlineTwoPhaseLifecycle_preservesCycleUntilCleared()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(1, DEP);
    context.tryStartConstruction(2, DEP);
    context.tryStartConstruction(3, DEP);

    context.finishConstructionAndSetReference(3, "ref");
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(3, DEP));

    context.clearCurrentReference(3);
    context.tryStartConstruction(3, DEP);
    assertThat(context.get(3)).isEqualTo(-1);
  }

  @Test
  public void testWithoutProxySupport_inlineOutOfOrderRemoval_middleAndTailSlots()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(1, DEP);
    context.tryStartConstruction(2, DEP);
    context.tryStartConstruction(3, DEP);
    context.tryStartConstruction(4, DEP);

    context.finishConstruction(3, null); // remove slot 2 of 4
    context.finishConstruction(2, null); // remove slot 1 of 3
    context.finishConstruction(1, null); // remove slot 0 of 2
    context.finishConstruction(4, null); // remove slot 0 of 1

    assertThat(context.isEmpty()).isTrue();
  }

  @Test
  public void testWithoutProxySupport_inlineOutOfOrderRemoval_headSlots()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.tryStartConstruction(11, DEP);
    context.tryStartConstruction(12, DEP);
    context.tryStartConstruction(13, DEP);
    context.tryStartConstruction(14, DEP);

    context.finishConstruction(11, null); // remove slot 0 of 4
    context.finishConstruction(12, null); // remove slot 0 of 3
    context.finishConstruction(14, null); // remove slot 1 of 2
    context.finishConstruction(13, null); // remove slot 0 of 1

    assertThat(context.isEmpty()).isTrue();
  }

  @Test
  public void testWithoutProxySupport_spilledTableExpansion_supportsOverInitialCapacity()
      throws InternalProvisionException {
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    for (int id = 1; id <= 20; id++) {
      context.tryStartConstruction(id, DEP);
    }

    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(1, DEP));
    assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(20, DEP));

    for (int id = 20; id >= 1; id--) {
      context.finishConstruction(id, null);
    }
    assertThat(context.isEmpty()).isTrue();
  }

  @Test
  public void testWithProxySupport_emptyGet_returnsMinusOne() {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    assertThat(context.get(1)).isEqualTo(-1);
  }

  @Test
  public void testWithProxySupport_emptyRemove_throwsIllegalStateException() {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    assertThrows(IllegalStateException.class, () -> context.remove(1));
  }

  @Test
  public void testWithProxySupport_firstConstruction_lazilyAllocatesTable()
      throws InternalProvisionException {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);

    Object proxy = context.tryStartConstruction(1, PROXYABLE_DEP);

    assertThat(proxy).isNull();
    assertThat(context.get(1)).isEqualTo(1);
  }

  @Test
  public void testWithProxySupport_referenceLifecycle_cachesAndClearsReference()
      throws InternalProvisionException {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    context.tryStartConstruction(1, PROXYABLE_DEP);
    Object instance = new Object();

    context.finishConstructionAndSetReference(1, instance);
    assertThat(context.tryStartConstruction(1, PROXYABLE_DEP)).isSameInstanceAs(instance);

    context.clearCurrentReference(1);
    assertThat(context.get(1)).isEqualTo(-1);
  }

  static final class Leaf {
    @Inject
    Leaf() {}
  }

  static final class Depth2 {
    final Leaf leaf;

    @Inject
    Depth2(Leaf leaf) {
      this.leaf = leaf;
    }
  }

  static final class Depth3 {
    final Depth2 d2;

    @Inject
    Depth3(Depth2 d2) {
      this.d2 = d2;
    }
  }

  static final class Depth4 {
    final Depth3 d3;

    @Inject
    Depth4(Depth3 d3) {
      this.d3 = d3;
    }
  }

  static final class Depth5 {
    final Depth4 d4;

    @Inject
    Depth5(Depth4 d4) {
      this.d4 = d4;
    }
  }

  static final class Depth6 {
    final Depth5 d5;

    @Inject
    Depth6(Depth5 d5) {
      this.d5 = d5;
    }
  }

  @Test
  public void testConcurrentProvisioning_withoutProxySupport_handlesShallowAndDeepGraphs()
      throws Exception {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
              }
            });
    assertConcurrentShallowAndDeepProvisioning(injector);
  }

  @Test
  public void testConcurrentProvisioning_withProxySupport_handlesShallowAndDeepGraphs()
      throws Exception {
    Injector injector = Guice.createInjector();
    assertConcurrentShallowAndDeepProvisioning(injector);
  }

  private static void assertConcurrentShallowAndDeepProvisioning(Injector injector)
      throws Exception {
    Provider<Depth3> shallowProvider = injector.getProvider(Depth3.class);
    Provider<Depth6> deepProvider = injector.getProvider(Depth6.class);

    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Callable<Void>> tasks = new ArrayList<>(threads);
    try {
      for (int t = 0; t < threads; t++) {
        tasks.add(() -> {
          start.await();
          for (int i = 0; i < 50; i++) {
            assertThat(shallowProvider.get().d2.leaf).isNotNull();
            assertThat(deepProvider.get().d5.d4.d3.d2.leaf).isNotNull();
          }
          return null;
        });
      }
      List<Future<Void>> futures = new ArrayList<>(threads);
      for (Callable<Void> task : tasks) {
        futures.add(pool.submit(task));
      }
      start.countDown();
      for (Future<Void> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  // Force a hash collision in the internal context table.
  @Test
  public void testWithoutProxySupport_forceHashCollision() throws InternalProvisionException {
    // Initial table size is 16, so we should be able to to force hash collisions using keys that
    // are === mod 16
    InternalContext.WithoutProxySupport context =
        new InternalContext.WithoutProxySupport(new Object[1]);
    context.insert(1, DEP);
    assertThat(context.get(1)).isEqualTo(1);
    context.insert(17, DEP);
    assertThat(context.get(17)).isEqualTo(2);
    context.insert(2, DEP);
    assertThat(context.get(2)).isEqualTo(3);
    context.insert(18, DEP);
    assertThat(context.get(18)).isEqualTo(4);
    context.remove(1); // This should trigger a shift
    assertThat(context.get(1)).isEqualTo(-1);
    assertThat(context.get(17)).isEqualTo(1);
    assertThat(context.get(2)).isEqualTo(2);
    assertThat(context.get(18)).isEqualTo(3);
    context.remove(2); // This should trigger a shift
    assertThat(context.get(1)).isEqualTo(-1);
    assertThat(context.get(17)).isEqualTo(1);
    assertThat(context.get(2)).isEqualTo(-1);
    assertThat(context.get(18)).isEqualTo(2);
  }

  @Test
  public void testWithProxySupport_throwsWhenWeCannotProxy() throws InternalProvisionException {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    context.tryStartConstruction(1, DEP);
    // cannot proxy a String
    InternalProvisionException ipe =
        assertThrows(InternalProvisionException.class, () -> context.tryStartConstruction(1, DEP));
    assertThat(ipe.toProvisionException()).hasMessageThat().contains("but it is not an interface");
  }

  @Test
  public void testWithProxySupport_returnsProxyWhenWeCan() throws InternalProvisionException {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    assertThat(context.tryStartConstruction(1, PROXYABLE_DEP)).isNull();
    Runnable proxy = context.tryStartConstruction(1, PROXYABLE_DEP);
    Runnable proxy2 = context.tryStartConstruction(1, PROXYABLE_DEP);
    assertThat(BytecodeGen.isCircularProxy(proxy)).isTrue();
    int[] called = new int[1];
    context.finishConstruction(1, (Runnable) () -> called[0]++);
    proxy.run(); // The proxy should call the real thing
    assertThat(called[0]).isEqualTo(1);
    proxy2.run(); // The proxy should call the real thing
    assertThat(called[0]).isEqualTo(2);
  }

  @Test
  public void testWithProxySupport_multipleCollidingProxiesAcrossAResize()
      throws InternalProvisionException {
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    // Initial table size is 16, so we should be able to to force hash collisions using keys that
    // are === mod 16
    assertThat(context.tryStartConstruction(1, PROXYABLE_DEP)).isNull();
    assertThat(context.get(1)).isEqualTo(1);
    assertThat(context.tryStartConstruction(17, PROXYABLE_DEP)).isNull();
    assertThat(context.get(17)).isEqualTo(2);
    // this will also collide with 1 after a resize
    assertThat(context.tryStartConstruction(33, PROXYABLE_DEP)).isNull();
    assertThat(context.get(33)).isEqualTo(3);
    Runnable proxy1 = context.tryStartConstruction(1, PROXYABLE_DEP);
    Runnable proxy2 = context.tryStartConstruction(17, PROXYABLE_DEP);
    Runnable proxy3 = context.tryStartConstruction(33, PROXYABLE_DEP);
    assertThat(BytecodeGen.isCircularProxy(proxy1)).isTrue();
    assertThat(BytecodeGen.isCircularProxy(proxy2)).isTrue();
    assertThat(BytecodeGen.isCircularProxy(proxy3)).isTrue();
    // Now force the table to resize.  It resizes to 32 after it is 2/3 full.
    for (int i = 2; i < 12; i++) {
      assertThat(context.tryStartConstruction(i, DEP)).isNull();
    }
    // Check where our original keys moved
    assertThat(context.get(1)).isEqualTo(1);
    assertThat(context.get(17)).isEqualTo(17); // no longer a collision
    assertThat(context.get(33)).isEqualTo(2); // still a collision with 1

    // Now complete the construction of the proxies and check that they call the right things.
    int[] called = new int[3];
    context.finishConstruction(1, (Runnable) () -> called[0] = 1);
    context.finishConstruction(17, (Runnable) () -> called[1] = 17);
    context.finishConstruction(33, (Runnable) () -> called[2] = 33);
    proxy1.run();
    assertThat(called).asList().containsExactly(1, 0, 0).inOrder();
    proxy2.run();
    assertThat(called).asList().containsExactly(1, 17, 0).inOrder();
    proxy3.run();
    assertThat(called).asList().containsExactly(1, 17, 33).inOrder();
  }

  // Force a hash collision in the internal context table.
  @Test
  public void testWithProxySupport_forceHashCollision() throws InternalProvisionException {
    // Initial table size is 16, so we should be able to to force hash collisions using keys that
    // are === mod 16
    InternalContext.WithProxySupport context = new InternalContext.WithProxySupport(new Object[1]);
    context.insert(1, DEP, null);
    assertThat(context.get(1)).isEqualTo(1);
    context.insert(17, DEP, null);
    assertThat(context.get(17)).isEqualTo(2);
    context.insert(2, DEP, null);
    assertThat(context.get(2)).isEqualTo(3);
    context.insert(18, DEP, null);
    assertThat(context.get(18)).isEqualTo(4);
    context.remove(1); // This should trigger a shift
    assertThat(context.get(1)).isEqualTo(-1);
    assertThat(context.get(17)).isEqualTo(1);
    assertThat(context.get(2)).isEqualTo(2);
    assertThat(context.get(18)).isEqualTo(3);
    context.remove(2); // This should trigger a shift
    assertThat(context.get(1)).isEqualTo(-1);
    assertThat(context.get(17)).isEqualTo(1);
    assertThat(context.get(2)).isEqualTo(-1);
    assertThat(context.get(18)).isEqualTo(2);
  }

  /**
   * Insert a bunch of keys and check that our 2 table implementations are storing them in the same
   * place.
   *
   * <p>While the code is somewhat duplicated we can at least ensure that the two implementations
   * are consistent.
   */
  @Test
  public void testFuzzTables() throws InternalProvisionException {
    int[] keys = IntStream.range(1, 1024 * 1024).toArray();

    Random rnd = new Random(12345);
    for (int i = 0; i < 30; i++) {
      InternalContext.WithoutProxySupport withoutProxySupport =
          new InternalContext.WithoutProxySupport(new Object[1]);
      InternalContext.WithProxySupport withProxySupport =
          new InternalContext.WithProxySupport(new Object[1]);
      for (int key : keys) {
        // insert throws on duplicates... so no need to check return values
        withoutProxySupport.insert(key, DEP);
        withProxySupport.insert(key, DEP, null);
        // They should have stored them in the same place.
        assertThat(withoutProxySupport.get(key)).isEqualTo(withProxySupport.get(key));
      }

      // Remove in a different order than how we inserted them.
      for (int key : shuffleArray(keys.clone(), rnd)) {
        // remove throws if we cannot find the key... so no need to check return values
        withoutProxySupport.remove(key);
        withProxySupport.remove(key);
      }
      // shuffle the keys so we insert in a different order next time, this ensures that we will
      // trigger some collisions
      shuffleArray(keys, rnd);
    }
  }

  private static int[] shuffleArray(int[] arr, Random rnd) {
    for (int i = arr.length - 1; i > 0; i--) {
      int index = rnd.nextInt(i + 1);
      // Simple swap
      int a = arr[index];
      arr[index] = arr[i];
      arr[i] = a;
    }
    return arr;
  }

  private static final class SimpleMapScope implements Scope {
    final Map<Key<?>, Object> values = new ConcurrentHashMap<>();

    @Override
    public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
      return () -> {
        @SuppressWarnings("unchecked") // values stores T keyed by Key<T>
        T cached = (T) values.get(key);
        if (cached != null) {
          return cached;
        }
        T created = unscoped.get();
        if (created != null) {
          values.put(key, created);
        }
        return created;
      };
    }
  }

  static final class JitCustomScopedTarget {
    @Inject
    JitCustomScopedTarget() {}
  }

  static final class NonNullCustomScopedConsumer {
    final String value;

    @Inject
    NonNullCustomScopedConsumer(@Named("custom-null-ip") String value) {
      this.value = value;
    }
  }

  @Test
  public void testForCustomScope_cacheHit_returnsCachedInstanceWithoutReenteringFactory() {
    SimpleMapScope customScope = new SimpleMapScope();
    Key<Integer> key = Key.get(Integer.class, Names.named("custom-scope-counter"));
    AtomicInteger creations = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(key).toProvider(creations::incrementAndGet).in(customScope);
              }
            });

    Provider<Integer> provider = injector.getProvider(key);
    assertThat(provider.get()).isEqualTo(1);
    assertThat(provider.get()).isEqualTo(1);
    assertThat(creations.get()).isEqualTo(1);
  }

  @Test
  public void testForCustomScope_cacheHit_bypassesInternalContext() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    AtomicReference<InjectorImpl> injectorRef = new AtomicReference<>();
    List<InternalContext> scopeEntryContexts = new ArrayList<>();
    List<InternalContext> unscopedCreationContexts = new ArrayList<>();
    Map<Key<?>, Object> values = new ConcurrentHashMap<>();
    Scope observingScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              scopeEntryContexts.add(injectorRef.get().getLocalContext());
              @SuppressWarnings("unchecked") // values stores T keyed by Key<T>
              T cached = (T) values.get(key);
              if (cached != null) {
                return cached;
              }
              T created = unscoped.get();
              values.put(key, created);
              return created;
            };
          }
        };
    Key<Integer> key = Key.get(Integer.class, Names.named("custom-context-bypass"));
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                Stage.DEVELOPMENT,
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bind(key)
                        .toProvider(() -> {
                          unscopedCreationContexts.add(injectorRef.get().getLocalContext());
                          return 42;
                        })
                        .in(observingScope);
                  }
                });
    injectorRef.set(injector);

    Provider<Integer> provider = injector.getProvider(key);
    assertThat(provider)
        .isInstanceOf(InternalFactoryToScopedProviderAdapter.ScopedDirectProvider.class);
    assertThat(provider.get()).isEqualTo(42);
    assertThat(provider.get()).isEqualTo(42);
    assertThat(scopeEntryContexts).containsExactly(null, null);
    assertThat(unscopedCreationContexts).hasSize(1);
    assertThat(unscopedCreationContexts.get(0)).isNotNull();
  }

  @Test
  public void testForCustomScope_makeProviderWithNullableFreestandingDep_bypassesInternalContext() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    AtomicReference<InjectorImpl> injectorRef = new AtomicReference<>();
    List<InternalContext> scopeEntryContexts = new ArrayList<>();
    Map<Key<?>, Object> values = new ConcurrentHashMap<>();
    Scope observingScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              scopeEntryContexts.add(injectorRef.get().getLocalContext());
              @SuppressWarnings("unchecked") // values stores T keyed by Key<T>
              T cached = (T) values.get(key);
              if (cached != null) {
                return cached;
              }
              T created = unscoped.get();
              values.put(key, created);
              return created;
            };
          }
        };
    Key<Integer> key = Key.get(Integer.class, Names.named("custom-dep-direct"));
    AtomicReference<Provider<Integer>> depProviderRef = new AtomicReference<>();
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                Stage.DEVELOPMENT,
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bind(key).toProvider(() -> 7).in(observingScope);
                    depProviderRef.set(binder().getProvider(Dependency.get(key)));
                  }
                });
    injectorRef.set(injector);

    Provider<Integer> depProvider = depProviderRef.get();
    assertThat(depProvider.get()).isEqualTo(7);
    assertThat(depProvider.get()).isEqualTo(7);
    assertThat(scopeEntryContexts).containsExactly(null, null);
  }

  @Test
  public void testForCustomScope_makeProviderWithNonNullableInjectionPointDep_rejectsNull() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope customScope = new SimpleMapScope();
    Key<String> key = Key.get(String.class, Names.named("custom-null-ip"));
    Dependency<?> nonNullIpDep =
        InjectionPoint.forConstructorOf(NonNullCustomScopedConsumer.class).getDependencies().get(0);
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                Stage.DEVELOPMENT,
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bind(key).toProvider(() -> null).in(customScope);
                  }
                });

    InternalFactory<?> factory = injector.getBinding(key).getInternalFactory();
    Provider<?> provider = factory.makeProvider(injector, nonNullIpDep);
    assertThat(provider).isInstanceOf(InternalFactory.DefaultProvider.class);
    ProvisionException pe = assertThrows(ProvisionException.class, provider::get);
    assertThat(pe).hasMessageThat().contains("[Guice/NullInjectedIntoNonNullable]");
  }

  @Retention(RetentionPolicy.RUNTIME)
  private @interface Nullable {}

  static final class NullableCustomScopedConsumer {
    final String value;

    @Inject
    NullableCustomScopedConsumer(@Nullable @Named("custom-nullable-ip") String value) {
      this.value = value;
    }
  }

  @Test
  public void
      testForCustomScope_makeProviderWithNullableInjectionPointDep_fallsBackToDefaultProvider() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope customScope = new SimpleMapScope();
    Key<String> key = Key.get(String.class, Names.named("custom-nullable-ip"));
    Dependency<?> nullableIpDep =
        InjectionPoint.forConstructorOf(NullableCustomScopedConsumer.class)
            .getDependencies()
            .get(0);
    assertThat(nullableIpDep.isNullable()).isTrue();
    assertThat(nullableIpDep.getInjectionPoint()).isNotNull();
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                Stage.DEVELOPMENT,
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bind(key).toProvider(() -> null).in(customScope);
                  }
                });

    InternalFactory<?> factory = injector.getBinding(key).getInternalFactory();
    Provider<?> provider = factory.makeProvider(injector, nullableIpDep);
    assertThat(provider).isInstanceOf(InternalFactory.DefaultProvider.class);
    assertThat(provider.get()).isNull();
  }

  @Test
  public void testForCustomScope_makeProviderWithMismatchedJitKey_fallsBackToDefaultProvider()
      throws ErrorsException {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope customScope = new SimpleMapScope();
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                Stage.DEVELOPMENT,
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bind(Key.get(JitCustomScopedTarget.class, Named.class))
                        .to(JitCustomScopedTarget.class)
                        .in(customScope);
                  }
                });
    Key<JitCustomScopedTarget> annotatedKey =
        Key.get(JitCustomScopedTarget.class, Names.named("jit-attr"));
    BindingImpl<JitCustomScopedTarget> jitBinding =
        injector.getBindingOrThrow(
            annotatedKey, new Errors(), InjectorImpl.JitLimitation.NEW_OR_EXISTING_JIT);
    Provider<? extends JitCustomScopedTarget> provider =
        jitBinding.getInternalFactory().makeProvider(injector, Dependency.get(annotatedKey));
    assertThat(provider).isInstanceOf(InternalFactory.DefaultProvider.class);
    assertThat(provider.get()).isNotNull();
  }

  @Test
  public void
      testForCustomScope_makeProviderWithMismatchedJitKeyAndProxiesDisabled_usesScopedDirectProvider()
          throws ErrorsException {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope customScope = new SimpleMapScope();
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                Stage.DEVELOPMENT,
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    binder().disableCircularProxies();
                    bind(Key.get(JitCustomScopedTarget.class, Named.class))
                        .to(JitCustomScopedTarget.class)
                        .in(customScope);
                  }
                });
    Key<JitCustomScopedTarget> annotatedKey =
        Key.get(JitCustomScopedTarget.class, Names.named("jit-attr-no-proxy"));
    BindingImpl<JitCustomScopedTarget> jitBinding =
        injector.getBindingOrThrow(
            annotatedKey, new Errors(), InjectorImpl.JitLimitation.NEW_OR_EXISTING_JIT);
    Provider<? extends JitCustomScopedTarget> provider =
        jitBinding.getInternalFactory().makeProvider(injector, Dependency.get(annotatedKey));
    assertThat(provider)
        .isInstanceOf(InternalFactoryToScopedProviderAdapter.ScopedDirectProvider.class);
    assertThat(provider.get()).isNotNull();
  }

  @Test
  public void testForCustomScope_providerThrows_attributesScopeSourceAndKey() {
    SimpleMapScope customScope = new SimpleMapScope();
    Key<String> scopedErrKey = Key.get(String.class, Names.named("custom-scope-err"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder()
                    .withSource("custom-scope-src")
                    .bind(scopedErrKey)
                    .toProvider(() -> {
                      throw new IllegalStateException("custom-scope-boom");
                    })
                    .in(customScope);
              }
            });

    Provider<String> provider = injector.getProvider(scopedErrKey);
    ProvisionException pe = assertThrows(ProvisionException.class, provider::get);
    assertThat(pe).hasMessageThat().contains("custom-scope-boom");
    assertThat(pe).hasMessageThat().contains("custom-scope-src");
    assertThat(pe).hasMessageThat().contains("custom-scope-err");
  }

  @Test
  public void testScopedDirectProvider_scopeProviderThrowsDirectly_attributesScopeSourceAndKey() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Scope throwingScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              throw new IllegalStateException("scope-direct-boom");
            };
          }
        };
    Key<String> scopedErrKey = Key.get(String.class, Names.named("scope-direct-err"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder()
                    .withSource("scope-direct-src")
                    .bind(scopedErrKey)
                    .toProvider(() -> "unused")
                    .in(throwingScope);
              }
            });

    Provider<String> provider = injector.getProvider(scopedErrKey);
    assertThat(provider)
        .isInstanceOf(InternalFactoryToScopedProviderAdapter.ScopedDirectProvider.class);
    ProvisionException pe = assertThrows(ProvisionException.class, provider::get);
    assertThat(pe).hasMessageThat().contains("scope-direct-boom");
    assertThat(pe).hasMessageThat().contains("scope-direct-src");
    assertThat(pe).hasMessageThat().contains("scope-direct-err");
  }

  interface ReentrantIfaceA {}

  static final class ReentrantImplA implements ReentrantIfaceA {
    final ReentrantIfaceB b;

    @Inject
    ReentrantImplA(ReentrantIfaceB b) {
      this.b = b;
    }
  }

  interface ReentrantIfaceB {}

  static final class ReentrantImplB implements ReentrantIfaceB {
    @Inject
    ReentrantImplB() {}
  }

  @Test
  public void testScopedDirectProvider_crossScopeReentrancy_withProxiesEnabled() {
    assertCrossScopeReentrancy(/* disableProxies= */ false);
  }

  interface ReentrantCycleIfaceA {
    String ping();
  }

  static final class ReentrantCycleImplA implements ReentrantCycleIfaceA {
    final ReentrantCycleHelper helper;

    @Inject
    ReentrantCycleImplA(ReentrantCycleHelper helper) {
      this.helper = helper;
    }

    @Override
    public String ping() {
      return "cycle-a";
    }
  }

  static final class ReentrantCycleHelper {
    final ReentrantCycleIfaceA a;

    @Inject
    ReentrantCycleHelper(ReentrantCycleIfaceA a) {
      this.a = a;
    }
  }

  static final class ReentrantCycleConsumer {
    final ReentrantCycleIfaceA a;

    @Inject
    ReentrantCycleConsumer(ReentrantCycleIfaceA a) {
      this.a = a;
    }
  }

  @Test
  public void
      testScopedDirectProvider_crossScopeReentrancyWithNullableMissAndCycle_preservesIsolation() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope scopeB = new SimpleMapScope();
    Key<String> nullBKey = Key.get(String.class, Names.named("nested-null-b"));
    AtomicReference<Provider<String>> directProviderB = new AtomicReference<>();
    AtomicBoolean enteredNestedNull = new AtomicBoolean();
    AtomicReference<String> nestedResult = new AtomicReference<>("unset");
    Scope scopeA =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              // Trigger a nullable custom-scope miss returning null on ScopeB while ScopeA holds
              // a non-nullable InjectionPoint dependency, then exercise ScopeA's cycle afterwards
              // so both clear and finally restore of (prevDep, prevOwner) are verified.
              if (directProviderB.get() != null && enteredNestedNull.compareAndSet(false, true)) {
                nestedResult.set(directProviderB.get().get());
              }
              return unscoped.get();
            };
          }
        };

    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ReentrantCycleIfaceA.class).to(ReentrantCycleImplA.class).in(scopeA);
                bind(nullBKey).toProvider(() -> null).in(scopeB);
              }
            });

    directProviderB.set(injector.getProvider(nullBKey));

    ReentrantCycleIfaceA a = injector.getInstance(ReentrantCycleConsumer.class).a;
    assertThat(a.ping()).isEqualTo("cycle-a");
    assertThat(enteredNestedNull.get()).isTrue();
    assertThat(nestedResult.get()).isNull();
  }

  static final class OuterNonNullScopedConsumer {
    final String value;

    @Inject
    OuterNonNullScopedConsumer(@Named("outer-scoped-null") String value) {
      this.value = value;
    }
  }

  @Test
  public void testScopedDirectProvider_nestedMissRestoresOuterDependencyAndOwner() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope scopeB = new SimpleMapScope();
    Key<String> outerKey = Key.get(String.class, Names.named("outer-scoped-null"));
    Key<String> nestedKey = Key.get(String.class, Names.named("nested-null-b"));
    AtomicReference<Provider<String>> directProviderB = new AtomicReference<>();
    Scope scopeA =
        new Scope() {
          @Override
          @SuppressWarnings("unchecked") // unscoped returns T = String for outerKey
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              if (directProviderB.get() != null) {
                assertThat(directProviderB.get().get()).isNull();
              }
              try {
                T val = unscoped.get();
                return val != null ? val : (T) "unscoped-returned-null";
              } catch (ProvisionException expectedNonNull) {
                assertThat(expectedNonNull).hasMessageThat().contains("OuterNonNullScopedConsumer");
                return (T) "unscoped-enforced-outer-nonnull";
              }
            };
          }
        };

    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(outerKey).toProvider(() -> null).in(scopeA);
                bind(nestedKey).toProvider(() -> null).in(scopeB);
              }
            });

    directProviderB.set(injector.getProvider(nestedKey));

    assertThat(injector.getInstance(OuterNonNullScopedConsumer.class).value)
        .isEqualTo("unscoped-enforced-outer-nonnull");
  }

  private static void awaitWaitingState(Thread thread) {
    long deadlineNanos = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadlineNanos) {
      if (thread.getState() == Thread.State.WAITING && isInCycleDetectingLock(thread)) {
        return;
      }
      LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
    }
    throw new AssertionError(
        "Timed out waiting for "
            + thread
            + " to park in CycleDetectingLock; last state="
            + thread.getState()
            + ", stack="
            + Arrays.toString(thread.getStackTrace()));
  }

  private static boolean isInCycleDetectingLock(Thread thread) {
    String lockClassPrefix = CycleDetectingLock.class.getName();
    for (StackTraceElement frame : thread.getStackTrace()) {
      if (frame.getClassName().startsWith(lockClassPrefix)
          && frame.getMethodName().equals("lockOrDetectPotentialLocksCycle")) {
        return true;
      }
    }
    return false;
  }

  @Test
  public void testSingletonScope_crossThreadDeadlock_insideUnscopedDoGet_usesSingletonKeyRawType()
      throws Exception {
    CountDownLatch aLocked = new CountDownLatch(1);
    CountDownLatch bAboutToWaitOnA = new CountDownLatch(1);
    AtomicInteger firstA = new AtomicInteger(1);
    AtomicReference<Thread> threadBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockConcreteB>> rawSingletonBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceA>> providerARef = new AtomicReference<>();
    Scope capturingSingletonScope =
        new Scope() {
          @Override
          @SuppressWarnings("unchecked") // guarded by raw type equals DeadlockConcreteB.class
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            Provider<T> singleton = Scopes.SINGLETON.scope(key, unscoped);
            if (key.getTypeLiteral().getRawType().equals(DeadlockConcreteB.class)) {
              rawSingletonBRef.set((Provider<DeadlockConcreteB>) singleton);
            }
            return singleton;
          }
        };

    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(DeadlockIfaceA.class)
                    .toProvider(() -> {
                      if (firstA.getAndSet(0) == 1) {
                        aLocked.countDown();
                        try {
                          assertThat(bAboutToWaitOnA.await(5, SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new RuntimeException(e);
                        }
                        awaitWaitingState(threadBRef.get());
                        // Directly invoke rawSingletonB inside unscoped doGet: clearing
                        // (prevDep, prevOwner) ensures SingletonScope uses DeadlockConcreteB
                        // rather than Thread A's enclosing DeadlockIfaceA dependency.
                        rawSingletonBRef.get().get();
                        return () -> "a";
                      }
                      return () -> "a-ok";
                    })
                    .in(Singleton.class);
                bind(DeadlockConcreteB.class)
                    .toProvider(() -> {
                      threadBRef.set(Thread.currentThread());
                      try {
                        assertThat(aLocked.await(5, SECONDS)).isTrue();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      }
                      bAboutToWaitOnA.countDown();
                      return new DeadlockConcreteB(providerARef.get().get());
                    })
                    .in(capturingSingletonScope);
              }
            });
    providerARef.set(injector.getProvider(DeadlockIfaceA.class));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> fA = pool.submit(() -> injector.getInstance(DeadlockIfaceA.class));
      Future<DeadlockConcreteB> fB =
          pool.submit(() -> injector.getInstance(DeadlockConcreteB.class));
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> fA.get(10, SECONDS));
      assertThat(failure).hasCauseThat().isInstanceOf(ProvisionException.class);
      assertThat(failure).hasCauseThat().hasMessageThat().contains("DeadlockConcreteB");
      assertThat(fB.get(10, SECONDS).a.ping()).isEqualTo("a-ok");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void testScopedDirectProvider_crossScopeReentrancy_withProxiesDisabled() {
    assertCrossScopeReentrancy(/* disableProxies= */ true);
  }

  private static void assertCrossScopeReentrancy(boolean disableProxies) {
    SimpleMapScope scopeB = new SimpleMapScope();
    AtomicReference<Provider<ReentrantImplB>> directProviderB = new AtomicReference<>();
    AtomicReference<ReentrantImplB> nestedResult = new AtomicReference<>();
    Scope scopeA =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              // Trigger a scope miss on ScopeB via its direct Provider while ScopeA's
              // InternalFactoryToScopedProviderAdapter has set (depA, unscopedAdapterA).
              if (directProviderB.get() != null) {
                nestedResult.set(directProviderB.get().get());
              }
              return unscoped.get();
            };
          }
        };

    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                if (disableProxies) {
                  binder().disableCircularProxies();
                }
                bind(ReentrantImplA.class).in(scopeA);
                bind(ReentrantIfaceA.class).to(ReentrantImplA.class);
                bind(ReentrantImplB.class).in(scopeB);
                bind(ReentrantIfaceB.class).to(ReentrantImplB.class);
              }
            });

    Provider<ReentrantImplB> providerB = injector.getProvider(ReentrantImplB.class);
    directProviderB.set(providerB);

    ReentrantIfaceA a = injector.getInstance(ReentrantIfaceA.class);
    assertThat(a).isInstanceOf(ReentrantImplA.class);
    assertThat(nestedResult.get()).isNotNull();
    // Subsequent hit on providerB returns the same ScopeB instance.
    assertThat(providerB.get()).isSameInstanceAs(nestedResult.get());
    assertThat(((ReentrantImplA) a).b).isSameInstanceAs(nestedResult.get());
  }

  interface DeadlockIfaceA {
    String ping();
  }

  interface DeadlockIfaceB {
    String ping();
  }

  static final class DeadlockConcreteB {
    final DeadlockIfaceA a;

    @Inject
    DeadlockConcreteB(DeadlockIfaceA a) {
      this.a = a;
    }
  }

  @Test
  public void testSingletonScope_crossThreadDeadlock_fromDirectCustomScope_createsCircularProxy()
      throws Exception {
    Scope delegatingSingletonScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return Scopes.SINGLETON.scope(key, unscoped);
          }
        };
    CyclicBarrier bothHoldLocks = new CyclicBarrier(2);
    AtomicReference<Provider<DeadlockIfaceA>> providerARef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceB>> providerBRef = new AtomicReference<>();

    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(DeadlockIfaceA.class)
                    .toProvider(() -> {
                      try {
                        bothHoldLocks.await(5, SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      } catch (Exception e) {
                        throw new RuntimeException(e);
                      }
                      DeadlockIfaceB b = providerBRef.get().get();
                      return () -> "A->" + b.ping();
                    })
                    .in(delegatingSingletonScope);
                bind(DeadlockIfaceB.class)
                    .toProvider(() -> {
                      try {
                        bothHoldLocks.await(5, SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      } catch (Exception e) {
                        throw new RuntimeException(e);
                      }
                      DeadlockIfaceA a = providerARef.get().get();
                      return () -> "B(" + (a != null) + ")";
                    })
                    .in(delegatingSingletonScope);
              }
            });

    providerARef.set(injector.getProvider(DeadlockIfaceA.class));
    providerBRef.set(injector.getProvider(DeadlockIfaceB.class));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // Fresh threads call ScopedDirectProvider before triggering SingletonScope deadlock.
      Future<DeadlockIfaceA> fA = pool.submit(() -> providerARef.get().get());
      Future<DeadlockIfaceB> fB = pool.submit(() -> providerBRef.get().get());
      DeadlockIfaceA a = fA.get(10, SECONDS);
      DeadlockIfaceB b = fB.get(10, SECONDS);
      assertThat(a.ping()).isEqualTo("A->B(true)");
      assertThat(b.ping()).isEqualTo("B(true)");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void testSingletonScope_crossThreadDeadlock_nullContextWithDisabledProxies_throws()
      throws Exception {
    CountDownLatch aLocked = new CountDownLatch(1);
    CountDownLatch bAboutToWaitOnA = new CountDownLatch(1);
    AtomicInteger firstA = new AtomicInteger(1);
    AtomicReference<Thread> threadBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceA>> rawSingletonARef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceB>> rawSingletonBRef = new AtomicReference<>();
    Scope capturingSingletonScope =
        new Scope() {
          @Override
          @SuppressWarnings("unchecked") // key matches DeadlockIfaceB
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            Provider<T> singleton = Scopes.SINGLETON.scope(key, unscoped);
            if (key.getTypeLiteral().getRawType().equals(DeadlockIfaceB.class)) {
              rawSingletonBRef.set((Provider<DeadlockIfaceB>) singleton);
            }
            return singleton;
          }
        };

    // Wrap DeadlockIfaceA directly with Scopes.SINGLETON rather than binding it in the shared
    // injector so Thread A never enters InternalContext before calling rawSingletonBRef.
    rawSingletonARef.set(
        Scopes.SINGLETON.scope(
            Key.get(DeadlockIfaceA.class),
            () -> {
              if (firstA.getAndSet(0) == 1) {
                aLocked.countDown();
                try {
                  assertThat(bAboutToWaitOnA.await(5, SECONDS)).isTrue();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new RuntimeException(e);
                }
                awaitWaitingState(threadBRef.get());
                DeadlockIfaceB b = rawSingletonBRef.get().get();
                return () -> "A->" + b.ping();
              }
              return () -> "a-ok";
            }));

    Guice.createInjector(
        Stage.DEVELOPMENT,
        new AbstractModule() {
          @Override
          protected void configure() {
            binder().disableCircularProxies();
            bind(DeadlockIfaceB.class)
                .toProvider(() -> {
                  threadBRef.set(Thread.currentThread());
                  try {
                    assertThat(aLocked.await(5, SECONDS)).isTrue();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                  }
                  bAboutToWaitOnA.countDown();
                  DeadlockIfaceA a = rawSingletonARef.get().get();
                  return () -> "B->" + a.ping();
                })
                .in(capturingSingletonScope);
          }
        });

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // Calling rawSingletonBRef from Thread A leaves InternalContext null with non-null injector.
      Future<DeadlockIfaceA> fA = pool.submit(() -> rawSingletonARef.get().get());
      Future<DeadlockIfaceB> fB = pool.submit(() -> rawSingletonBRef.get().get());
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> fA.get(10, SECONDS));
      assertThat(failure).hasCauseThat().isInstanceOf(ProvisionException.class);
      assertThat(failure)
          .hasCauseThat()
          .hasMessageThat()
          .contains("circular dependencies are disabled");
      assertThat(fB.get(10, SECONDS).ping()).isEqualTo("B->a-ok");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void
      testSingletonScope_crossThreadDeadlock_nullContextWithEnabledProxies_createsCircularProxy()
          throws Exception {
    CountDownLatch aLocked = new CountDownLatch(1);
    CountDownLatch bAboutToWaitOnA = new CountDownLatch(1);
    AtomicInteger firstA = new AtomicInteger(1);
    AtomicReference<Thread> threadBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceA>> rawSingletonARef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceB>> rawSingletonBRef = new AtomicReference<>();
    Scope capturingSingletonScope =
        new Scope() {
          @Override
          @SuppressWarnings("unchecked") // key matches DeadlockIfaceB
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            Provider<T> singleton = Scopes.SINGLETON.scope(key, unscoped);
            if (key.getTypeLiteral().getRawType().equals(DeadlockIfaceB.class)) {
              rawSingletonBRef.set((Provider<DeadlockIfaceB>) singleton);
            }
            return singleton;
          }
        };

    // Wrap DeadlockIfaceA directly with Scopes.SINGLETON so Thread A never enters InternalContext
    // before calling rawSingletonBRef, while circular proxies remain enabled on the injector.
    rawSingletonARef.set(
        Scopes.SINGLETON.scope(
            Key.get(DeadlockIfaceA.class),
            () -> {
              if (firstA.getAndSet(0) == 1) {
                aLocked.countDown();
                try {
                  assertThat(bAboutToWaitOnA.await(5, SECONDS)).isTrue();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new RuntimeException(e);
                }
                awaitWaitingState(threadBRef.get());
                DeadlockIfaceB b = rawSingletonBRef.get().get();
                assertThat(BytecodeGen.isCircularProxy(b)).isTrue();
                return () -> "A->" + b.ping();
              }
              return () -> "a-ok";
            }));

    Guice.createInjector(
        Stage.DEVELOPMENT,
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(DeadlockIfaceB.class)
                .toProvider(() -> {
                  threadBRef.set(Thread.currentThread());
                  try {
                    assertThat(aLocked.await(5, SECONDS)).isTrue();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                  }
                  bAboutToWaitOnA.countDown();
                  DeadlockIfaceA a = rawSingletonARef.get().get();
                  return () -> "B(" + (a != null) + ")";
                })
                .in(capturingSingletonScope);
          }
        });

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<DeadlockIfaceA> fA = pool.submit(() -> rawSingletonARef.get().get());
      Future<DeadlockIfaceB> fB = pool.submit(() -> rawSingletonBRef.get().get());
      DeadlockIfaceA a = fA.get(10, SECONDS);
      DeadlockIfaceB b = fB.get(10, SECONDS);
      assertThat(a.ping()).isEqualTo("A->B(true)");
      assertThat(b.ping()).isEqualTo("B(true)");
    } finally {
      pool.shutdownNow();
    }
  }

  static final class OuterDeadlockConsumer {
    final DeadlockIfaceB outer;

    @Inject
    OuterDeadlockConsumer(@Named("outer") DeadlockIfaceB outer) {
      this.outer = outer;
    }
  }

  @Test
  public void
      testSingletonScope_crossThreadDeadlock_foreignDependencyOwner_usesSingletonKeyRawType()
          throws Exception {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    CountDownLatch aLocked = new CountDownLatch(1);
    CountDownLatch bAboutToWaitOnA = new CountDownLatch(1);
    AtomicInteger firstA = new AtomicInteger(1);
    AtomicReference<Thread> threadBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockConcreteB>> rawSingletonBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceA>> providerARef = new AtomicReference<>();
    AtomicReference<Injector> injectorRef = new AtomicReference<>();
    Scope capturingSingletonScope =
        new Scope() {
          @Override
          @SuppressWarnings("unchecked") // guarded by raw type equals DeadlockConcreteB.class
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            Provider<T> singleton = Scopes.SINGLETON.scope(key, unscoped);
            if (key.getTypeLiteral().getRawType().equals(DeadlockConcreteB.class)) {
              rawSingletonBRef.set((Provider<DeadlockConcreteB>) singleton);
            }
            return singleton;
          }
        };
    Scope outerCustomScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              if (key.getTypeLiteral().getRawType().equals(DeadlockIfaceB.class)) {
                // Foreign dependencyOwner (outerCustomScope's adapter for DeadlockIfaceB) is
                // active while calling DeadlockConcreteB's raw SingletonScope directly.
                rawSingletonBRef.get().get();
              }
              return unscoped.get();
            };
          }
        };

    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(DeadlockIfaceA.class)
                    .toProvider(() -> {
                      if (firstA.getAndSet(0) == 1) {
                        aLocked.countDown();
                        try {
                          assertThat(bAboutToWaitOnA.await(5, SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new RuntimeException(e);
                        }
                        // Wait until Thread B is parked inside Lock(DeadlockIfaceA) so Thread A
                        // deterministically detects the cycle inside rawSingletonBRef.get().get().
                        awaitWaitingState(threadBRef.get());
                        injectorRef.get().getInstance(OuterDeadlockConsumer.class);
                        return () -> "a";
                      }
                      return () -> "a-ok";
                    })
                    .in(Singleton.class);
                bind(DeadlockConcreteB.class)
                    .toProvider(() -> {
                      threadBRef.set(Thread.currentThread());
                      try {
                        assertThat(aLocked.await(5, SECONDS)).isTrue();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      }
                      bAboutToWaitOnA.countDown();
                      return new DeadlockConcreteB(providerARef.get().get());
                    })
                    .in(capturingSingletonScope);
                bind(Key.get(DeadlockIfaceB.class, Names.named("outer")))
                    .toProvider(() -> () -> "outer")
                    .in(outerCustomScope);
              }
            });
    injectorRef.set(injector);
    providerARef.set(injector.getProvider(DeadlockIfaceA.class));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // Thread A holds Lock(DeadlockIfaceA), waits until Thread B holds Lock(DeadlockConcreteB)
      // and is parked waiting on Lock(DeadlockIfaceA), then enters outerCustomScope(DeadlockIfaceB)
      // and calls rawSingletonB directly. Thread A must detect the cycle using DeadlockConcreteB's
      // raw type rather than the foreign DeadlockIfaceB dependency.
      Future<?> fA = pool.submit(() -> injector.getInstance(DeadlockIfaceA.class));
      Future<DeadlockConcreteB> fB =
          pool.submit(() -> injector.getInstance(DeadlockConcreteB.class));
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> fA.get(10, SECONDS));
      assertThat(failure).hasCauseThat().isInstanceOf(ProvisionException.class);
      assertThat(failure).hasCauseThat().hasMessageThat().contains("DeadlockConcreteB");
      assertThat(fB.get(10, SECONDS).a.ping()).isEqualTo("a-ok");
    } finally {
      pool.shutdownNow();
    }
  }

  interface LinkedCustomCycleIface {
    String ping();
  }

  static final class LinkedCustomCycleImpl implements LinkedCustomCycleIface {
    final LinkedCustomCycleHelper helper;

    @Inject
    LinkedCustomCycleImpl(LinkedCustomCycleHelper helper) {
      this.helper = helper;
    }

    @Override
    public String ping() {
      return "impl";
    }
  }

  static final class LinkedCustomCycleHelper {
    final LinkedCustomCycleIface iface;

    @Inject
    LinkedCustomCycleHelper(LinkedCustomCycleIface iface) {
      this.iface = iface;
    }
  }

  @Test
  public void
      testForCustomScope_mismatchedCircularProxySettingInChildInjector_rejectsCircularProxy() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope customScope = new SimpleMapScope();
    Injector parent =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(LinkedCustomCycleImpl.class).in(customScope);
                bind(LinkedCustomCycleIface.class).to(LinkedCustomCycleImpl.class);
              }
            });
    AtomicReference<Provider<LinkedCustomCycleImpl>> childLookupRef = new AtomicReference<>();
    parent.createChildInjector(
        new AbstractModule() {
          @Override
          protected void configure() {
            binder().disableCircularProxies();
            childLookupRef.set(binder().getProvider(LinkedCustomCycleImpl.class));
          }
        });

    Provider<LinkedCustomCycleImpl> childProvider = childLookupRef.get();
    ProvisionException failure = assertThrows(ProvisionException.class, childProvider::get);
    assertThat(failure).hasMessageThat().contains("[Guice/CircularProxyDisabled]");
    assertThat(failure).hasMessageThat().contains("circular dependencies are disabled");
  }

  @Test
  public void testForCustomScope_linkedInterfaceWithCircularProxiesEnabled_allowsCircularProxy() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope customScope = new SimpleMapScope();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(LinkedCustomCycleIface.class).to(LinkedCustomCycleImpl.class).in(customScope);
              }
            });

    Provider<LinkedCustomCycleIface> provider = injector.getProvider(LinkedCustomCycleIface.class);
    assertThat(provider)
        .isInstanceOf(InternalFactoryToScopedProviderAdapter.ScopedDirectProvider.class);
    LinkedCustomCycleIface instance = provider.get();
    assertThat(instance.ping()).isEqualTo("impl");
  }

  static final class NestedNullableCustomConsumer {
    final String value;

    @Inject
    NestedNullableCustomConsumer(@Nullable @Named("nested-nullable-val") String value) {
      this.value = value;
    }
  }

  @Test
  public void testForCustomScope_nestedScopedAdapterGet_restoresOuterDependencyAndOwner() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    SimpleMapScope scopeB = new SimpleMapScope();
    Key<String> outerKey = Key.get(String.class, Names.named("outer-scoped-null"));
    Key<String> nestedKey = Key.get(String.class, Names.named("nested-nullable-val"));
    AtomicReference<Injector> injectorRef = new AtomicReference<>();
    Scope scopeA =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> {
              // Invoke nested InternalFactoryToScopedProviderAdapter.get() via an @Inject
              // consumer using a nullable dependency, then ensure normal return restores the
              // outer (prevDep, prevOwner) before calling unscoped.get().
              assertThat(injectorRef.get().getInstance(NestedNullableCustomConsumer.class).value)
                  .isEqualTo("nested-ok");
              return unscoped.get();
            };
          }
        };

    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(outerKey).toProvider(() -> null).in(scopeA);
                bind(nestedKey).toProvider(() -> "nested-ok").in(scopeB);
              }
            });
    injectorRef.set(injector);

    ProvisionException failure =
        assertThrows(
            ProvisionException.class, () -> injector.getInstance(OuterNonNullScopedConsumer.class));
    assertThat(failure).hasMessageThat().contains("[Guice/NullInjectedIntoNonNullable]");
    assertThat(failure).hasMessageThat().contains("OuterNonNullScopedConsumer");
  }

  static final class DeadlockConcreteIfaceB implements DeadlockIfaceB {
    final DeadlockIfaceA a;

    @Inject
    DeadlockConcreteIfaceB(DeadlockIfaceA a) {
      this.a = a;
    }

    @Override
    public String ping() {
      return "b(" + (a != null) + ")";
    }
  }

  static final class DeadlockIfaceBConsumer {
    final DeadlockIfaceB b;

    @Inject
    DeadlockIfaceBConsumer(DeadlockIfaceB b) {
      this.b = b;
    }
  }

  @Test
  public void testSingletonScope_crossThreadDeadlock_sameDependencyOwner_createsCircularProxy()
      throws Exception {
    CountDownLatch aLocked = new CountDownLatch(1);
    CountDownLatch bAboutToWaitOnA = new CountDownLatch(1);
    AtomicInteger firstA = new AtomicInteger(1);
    AtomicReference<Thread> threadBRef = new AtomicReference<>();
    AtomicReference<Provider<DeadlockIfaceA>> providerARef = new AtomicReference<>();
    AtomicReference<Injector> injectorRef = new AtomicReference<>();
    Scope delegatingSingletonScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return Scopes.SINGLETON.scope(key, unscoped);
          }
        };

    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(DeadlockIfaceA.class)
                    .toProvider(() -> {
                      if (firstA.getAndSet(0) == 1) {
                        aLocked.countDown();
                        try {
                          assertThat(bAboutToWaitOnA.await(5, SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new RuntimeException(e);
                        }
                        awaitWaitingState(threadBRef.get());
                        // DeadlockIfaceB links to DeadlockConcreteIfaceB in
                        // delegatingSingletonScope,
                        // so ForCustomScope.get sets dependencyOwner == creator with interface
                        // Dependency<DeadlockIfaceB> and SingletonScope must create a proxy.
                        DeadlockIfaceB b =
                            injectorRef.get().getInstance(DeadlockIfaceBConsumer.class).b;
                        assertThat(BytecodeGen.isCircularProxy(b)).isTrue();
                        return () -> "A->" + b.ping();
                      }
                      return () -> "a-ok";
                    })
                    .in(Singleton.class);
                bind(DeadlockIfaceB.class).to(DeadlockConcreteIfaceB.class);
                bind(DeadlockConcreteIfaceB.class)
                    .toProvider(() -> {
                      threadBRef.set(Thread.currentThread());
                      try {
                        assertThat(aLocked.await(5, SECONDS)).isTrue();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      }
                      bAboutToWaitOnA.countDown();
                      return new DeadlockConcreteIfaceB(providerARef.get().get());
                    })
                    .in(delegatingSingletonScope);
              }
            });
    injectorRef.set(injector);
    providerARef.set(injector.getProvider(DeadlockIfaceA.class));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<DeadlockIfaceA> fA = pool.submit(() -> injector.getInstance(DeadlockIfaceA.class));
      Future<DeadlockConcreteIfaceB> fB =
          pool.submit(() -> injector.getInstance(DeadlockConcreteIfaceB.class));
      DeadlockIfaceA a = fA.get(10, SECONDS);
      DeadlockConcreteIfaceB b = fB.get(10, SECONDS);
      assertThat(a.ping()).isEqualTo("A->b(true)");
      assertThat(b.ping()).isEqualTo("b(true)");
    } finally {
      pool.shutdownNow();
    }
  }
}
