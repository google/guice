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
import static org.junit.Assert.assertThrows;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Provider;
import com.google.inject.spi.Dependency;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
}
