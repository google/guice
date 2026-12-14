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
import static org.junit.Assume.assumeFalse;

import com.google.errorprone.annotations.CanIgnoreReturnValue;
import com.google.inject.AbstractModule;
import com.google.inject.Asserts;
import com.google.inject.BindingAnnotation;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.MembersInjector;
import com.google.inject.Module;
import com.google.inject.PrivateModule;
import com.google.inject.ProvidedBy;
import com.google.inject.Provider;
import com.google.inject.ProvisionException;
import com.google.inject.Scope;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.matcher.Matchers;
import com.google.inject.multibindings.MapBinder;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.ProviderInstanceBinding;
import com.google.inject.spi.ProviderLookup;
import com.google.inject.spi.ProviderWithDependencies;
import com.google.inject.spi.ProvisionListener;
import com.google.inject.spi.Toolable;
import com.google.inject.util.Modules;
import com.google.inject.util.Providers;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

  interface ExposedErrorIface {}

  interface LinkedErrorIface extends ExposedErrorIface {}

  static final class FailingScopedImpl implements LinkedErrorIface {
    @Inject
    FailingScopedImpl() {
      throw new IllegalStateException("boom-in-scoped-ctor");
    }
  }

  interface LinkedNullIface {}

  static final class NonNullConsumer {
    final LinkedNullIface dep;

    @Inject
    NonNullConsumer(LinkedNullIface dep) {
      this.dep = dep;
    }
  }

  static final class NullIfaceProvider implements Provider<LinkedNullIface> {
    @Override
    public LinkedNullIface get() {
      return null;
    }
  }

  @Test
  public void testDelegatingProvider_scopedFailure_preservesHopSources() {
    SimpleMapScope customScope = new SimpleMapScope();
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                install(
                    new PrivateModule() {
                      @Override
                      protected void configure() {
                        bind(FailingScopedImpl.class).in(customScope);
                        bind(LinkedErrorIface.class).to(FailingScopedImpl.class);
                        bind(ExposedErrorIface.class).to(LinkedErrorIface.class);
                        expose(ExposedErrorIface.class);
                      }
                    });
              }
            });

    Provider<ExposedErrorIface> exposedProvider = injector.getProvider(ExposedErrorIface.class);
    ProvisionException pe = assertThrows(ProvisionException.class, exposedProvider::get);

    assertThat(pe).hasMessageThat().contains("boom-in-scoped-ctor");
    assertThat(pe).hasMessageThat().contains("FailingScopedImpl");
    assertThat(pe).hasMessageThat().contains("LinkedErrorIface");
    assertThat(pe).hasMessageThat().contains("ExposedErrorIface");
  }

  @Test
  public void testDelegatingProvider_linkedSingleton_cachesSingleInstance() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(LookedUpIface.class).to(LookedUpImpl.class);
              }
            });

    Provider<LookedUpIface> lazyLinkedSingleton = injector.getProvider(LookedUpIface.class);
    LookedUpIface first = lazyLinkedSingleton.get();

    assertThat(lazyLinkedSingleton.get()).isSameInstanceAs(first);
    assertThat(injector.getInstance(LookedUpImpl.class)).isSameInstanceAs(first);
  }

  @Test
  public void testDelegatingProvider_linkedNullableSingleton_freestandingGetReturnsNull() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(LinkedNullIface.class)
                    .toProvider(Key.get(NullIfaceProvider.class))
                    .in(Singleton.class);
              }
            });

    assertThat(injector.getProvider(LinkedNullIface.class).get()).isNull();
  }

  @Test
  public void testDelegatingProvider_linkedNullableSingleton_nonNullableParamThrows() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(LinkedNullIface.class)
                    .toProvider(Key.get(NullIfaceProvider.class))
                    .in(Singleton.class);
              }
            });

    ProvisionException nullPe =
        assertThrows(ProvisionException.class, () -> injector.getInstance(NonNullConsumer.class));

    assertThat(nullPe).hasMessageThat().contains("null returned by binding");
    assertThat(nullPe).hasMessageThat().contains("NonNullConsumer");
  }

  interface LookedUpIface {}

  @Singleton
  static final class LookedUpImpl implements LookedUpIface {
    @Inject
    LookedUpImpl() {}
  }

  private static Provider<String> createInitializedLookupProvider(
      AtomicReference<WeakReference<Object>> sourceRef,
      AtomicReference<WeakReference<ProviderLookup<String>>> lookupRef) {
    Object source = new Object();
    ProviderLookup<String> lookup = new ProviderLookup<>(source, Key.get(String.class));
    sourceRef.set(new WeakReference<>(source));
    lookupRef.set(new WeakReference<>(lookup));
    Provider<String> provider = lookup.getProvider();
    lookup.initializeDelegate(() -> "gc-safe");
    return provider;
  }

  @Test
  public void testProviderLookup_keyAndDependencyConstructors_haveEqualityAndToStringParity() {
    Key<String> stringKey = Key.get(String.class);
    ProviderLookup<String> keyLookup = new ProviderLookup<>("src", stringKey);
    ProviderLookup<String> depLookup = new ProviderLookup<>("src", Dependency.get(stringKey));

    assertThat(keyLookup).isEqualTo(depLookup);
    assertThat(depLookup).isEqualTo(keyLookup);
    assertThat(keyLookup.hashCode()).isEqualTo(depLookup.hashCode());
    assertThat(keyLookup.toString()).isEqualTo(depLookup.toString());
  }

  @Test
  public void testProviderLookup_beforeInitialize_throwsIllegalState() {
    ProviderLookup<String> lookup = new ProviderLookup<>("src", Key.get(String.class));
    Provider<String> provider = lookup.getProvider();

    assertThrows(IllegalStateException.class, provider::get);
  }

  @Test
  public void testProviderLookup_beforeInitialize_formatsToString() {
    ProviderLookup<String> lookup = new ProviderLookup<>("src", Key.get(String.class));
    Provider<String> provider = lookup.getProvider();

    assertThat(provider.toString()).isEqualTo("Provider<java.lang.String>");
  }

  @Test
  public void testProviderLookup_afterInitialize_delegatesToProvider() {
    ProviderLookup<String> lookup = new ProviderLookup<>("src", Key.get(String.class));
    Provider<String> p1 = lookup.getProvider();
    Provider<String> p2 = lookup.getProvider();

    lookup.initializeDelegate(() -> "hello");

    assertThat(p1.get()).isEqualTo("hello");
    assertThat(p2.get()).isEqualTo("hello");
    assertThat(lookup.getDelegate().get()).isEqualTo("hello");
  }

  @Test
  public void testProviderLookup_afterInitialize_rejectsReinitialization() {
    ProviderLookup<String> lookup = new ProviderLookup<>("src", Key.get(String.class));
    lookup.initializeDelegate(() -> "hello");

    assertThrows(IllegalStateException.class, () -> lookup.initializeDelegate(() -> "again"));
  }

  @Test
  public void testProviderLookup_returnedProvider_doesNotRetainLookupOrSource() {
    AtomicReference<WeakReference<Object>> sourceRef = new AtomicReference<>();
    AtomicReference<WeakReference<ProviderLookup<String>>> lookupRef = new AtomicReference<>();
    Provider<String> gcSafeProvider = createInitializedLookupProvider(sourceRef, lookupRef);
    try {
      Asserts.awaitClear(lookupRef.get());
      Asserts.awaitClear(sourceRef.get());
      assertThat(gcSafeProvider.get()).isEqualTo("gc-safe");
    } finally {
      Reference.reachabilityFence(gcSafeProvider);
    }
  }

  @Test
  public void testProviderLookup_modulesOverride_resolvesChainedSingleton() {
    AtomicReference<Provider<LookedUpIface>> lookedUp = new AtomicReference<>();
    AbstractModule baseModule =
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(LookedUpIface.class).to(LookedUpImpl.class);
            lookedUp.set(getProvider(LookedUpIface.class));
          }
        };

    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION, Modules.override(baseModule).with(new AbstractModule() {}));
    LookedUpIface direct = injector.getInstance(LookedUpIface.class);

    assertThat(lookedUp.get().get()).isSameInstanceAs(direct);
    assertThat(lookedUp.get().get()).isSameInstanceAs(direct);
  }

  interface OptionalDirectIface {}

  @Singleton
  static final class OptionalDirectImpl implements OptionalDirectIface {
    @Inject
    OptionalDirectImpl() {}
  }

  @Test
  public void testOptionalBinderDirectType_withoutListener_delegatesToTerminalSingleton() {
    Injector withoutListener =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(binder(), OptionalDirectIface.class)
                    .setBinding()
                    .to(OptionalDirectImpl.class);
              }
            });
    Provider<OptionalDirectIface> p = withoutListener.getProvider(OptionalDirectIface.class);

    assertThat(p.get()).isSameInstanceAs(withoutListener.getInstance(OptionalDirectImpl.class));
    assertThat(p.get()).isSameInstanceAs(withoutListener.getInstance(OptionalDirectImpl.class));
  }

  @Test
  public void testOptionalBinderDirectType_withProvisionListener_invokesListenerOnEveryGet() {
    AtomicInteger listenerCalls = new AtomicInteger();
    Injector withListener =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(binder(), OptionalDirectIface.class)
                    .setBinding()
                    .to(OptionalDirectImpl.class);
                bindListener(
                    Matchers.any(),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        if (provision
                            .getBinding()
                            .getKey()
                            .equals(Key.get(OptionalDirectIface.class))) {
                          listenerCalls.incrementAndGet();
                        }
                        provision.provision();
                      }
                    });
              }
            });
    Provider<OptionalDirectIface> listenedProvider =
        withListener.getProvider(OptionalDirectIface.class);
    int before = listenerCalls.get();

    listenedProvider.get();
    listenedProvider.get();

    assertThat(listenerCalls.get() - before).isEqualTo(2);
  }

  @Test
  public void testOptionalBinderOptionalProviders_constantBinding_development() {
    assertOptionalConstantBinding(Stage.DEVELOPMENT);
  }

  @Test
  public void testOptionalBinderOptionalProviders_constantBinding_production() {
    assertOptionalConstantBinding(Stage.PRODUCTION);
  }

  private static void assertOptionalConstantBinding(Stage stage) {
    Key<java.util.Optional<String>> javaConstKey =
        Key.get(new TypeLiteral<java.util.Optional<String>>() {}, Names.named("const"));
    Key<com.google.common.base.Optional<String>> guavaConstKey =
        Key.get(
            new TypeLiteral<com.google.common.base.Optional<String>>() {}, Names.named("const"));
    Injector injector =
        Guice.createInjector(
            stage,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("const")))
                    .setBinding()
                    .toInstance("const-val");
              }
            });

    assertThat(injector.getProvider(javaConstKey).get()).hasValue("const-val");
    assertThat(injector.getProvider(guavaConstKey).get().get()).isEqualTo("const-val");
  }

  @Test
  public void testOptionalBinderOptionalProviders_singletonAndPreInitLookup_development() {
    assertOptionalSingletonAndPreInitLookup(Stage.DEVELOPMENT);
  }

  @Test
  public void testOptionalBinderOptionalProviders_singletonAndPreInitLookup_production() {
    assertOptionalSingletonAndPreInitLookup(Stage.PRODUCTION);
  }

  private static void assertOptionalSingletonAndPreInitLookup(Stage stage) {
    AtomicReference<Provider<java.util.Optional<OptionalDirectIface>>> lookedUpJavaOpt =
        new AtomicReference<>();
    AtomicReference<Provider<com.google.common.base.Optional<OptionalDirectIface>>>
        lookedUpGuavaOpt = new AtomicReference<>();
    Key<java.util.Optional<OptionalDirectIface>> javaSingKey =
        Key.get(new TypeLiteral<java.util.Optional<OptionalDirectIface>>() {});
    Key<com.google.common.base.Optional<OptionalDirectIface>> guavaSingKey =
        Key.get(new TypeLiteral<com.google.common.base.Optional<OptionalDirectIface>>() {});

    Guice.createInjector(
        stage,
        new AbstractModule() {
          @Override
          protected void configure() {
            binder().disableCircularProxies();
            OptionalBinder.newOptionalBinder(binder(), OptionalDirectIface.class)
                .setBinding()
                .to(OptionalDirectImpl.class);
            lookedUpJavaOpt.set(getProvider(javaSingKey));
            lookedUpGuavaOpt.set(getProvider(guavaSingKey));
          }
        });

    java.util.Optional<OptionalDirectIface> s1 = lookedUpJavaOpt.get().get();
    java.util.Optional<OptionalDirectIface> s2 = lookedUpJavaOpt.get().get();
    assertThat(s1).isPresent();
    assertThat(s2.get()).isSameInstanceAs(s1.get());
    com.google.common.base.Optional<OptionalDirectIface> g1 = lookedUpGuavaOpt.get().get();
    com.google.common.base.Optional<OptionalDirectIface> g2 = lookedUpGuavaOpt.get().get();
    assertThat(g1.get()).isSameInstanceAs(s1.get());
    assertThat(g2.get()).isSameInstanceAs(s1.get());
  }

  @Test
  public void testOptionalBinderOptionalProviders_nullSingleton_development() {
    assertOptionalNullSingleton(Stage.DEVELOPMENT);
  }

  @Test
  public void testOptionalBinderOptionalProviders_nullSingleton_production() {
    assertOptionalNullSingleton(Stage.PRODUCTION);
  }

  private static void assertOptionalNullSingleton(Stage stage) {
    Key<java.util.Optional<LinkedNullIface>> javaNullSingKey =
        Key.get(new TypeLiteral<java.util.Optional<LinkedNullIface>>() {});
    Key<com.google.common.base.Optional<LinkedNullIface>> guavaNullSingKey =
        Key.get(new TypeLiteral<com.google.common.base.Optional<LinkedNullIface>>() {});
    Injector injector =
        Guice.createInjector(
            stage,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                OptionalBinder.newOptionalBinder(binder(), LinkedNullIface.class)
                    .setBinding()
                    .toProvider(NullIfaceProvider.class)
                    .in(Singleton.class);
              }
            });

    assertThat(injector.getProvider(javaNullSingKey).get()).isEmpty();
    assertThat(injector.getProvider(guavaNullSingKey).get().isPresent()).isFalse();
  }

  @Test
  public void testOptionalBinderOptionalProviders_customScopedCacheHit_development() {
    assertOptionalCustomScopedCacheHit(Stage.DEVELOPMENT);
  }

  @Test
  public void testOptionalBinderOptionalProviders_customScopedCacheHit_production() {
    assertOptionalCustomScopedCacheHit(Stage.PRODUCTION);
  }

  private static void assertOptionalCustomScopedCacheHit(Stage stage) {
    SimpleMapScope customScope = new SimpleMapScope();
    AtomicInteger scopedCreations = new AtomicInteger();
    Key<java.util.Optional<String>> javaScopedKey =
        Key.get(new TypeLiteral<java.util.Optional<String>>() {}, Names.named("scoped"));
    Key<com.google.common.base.Optional<String>> guavaScopedKey =
        Key.get(
            new TypeLiteral<com.google.common.base.Optional<String>>() {}, Names.named("scoped"));

    Injector injector =
        Guice.createInjector(
            stage,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("scoped")))
                    .setBinding()
                    .toProvider(() -> {
                      scopedCreations.incrementAndGet();
                      return "v1";
                    })
                    .in(customScope);
              }
            });

    Provider<java.util.Optional<String>> javaScopedProv = injector.getProvider(javaScopedKey);
    Provider<com.google.common.base.Optional<String>> guavaScopedProv =
        injector.getProvider(guavaScopedKey);

    assertThat(javaScopedProv.get()).hasValue("v1");
    assertThat(guavaScopedProv.get().get()).isEqualTo("v1");
    assertThat(scopedCreations.get()).isEqualTo(1);
  }

  @Test
  public void testOptionalBinderOptionalProviders_customScopedNull_development() {
    assertOptionalCustomScopedNull(Stage.DEVELOPMENT);
  }

  @Test
  public void testOptionalBinderOptionalProviders_customScopedNull_production() {
    assertOptionalCustomScopedNull(Stage.PRODUCTION);
  }

  private static void assertOptionalCustomScopedNull(Stage stage) {
    SimpleMapScope customScope = new SimpleMapScope();
    AtomicReference<String> scopedValue = new AtomicReference<>("v1");
    Key<java.util.Optional<String>> javaScopedKey =
        Key.get(new TypeLiteral<java.util.Optional<String>>() {}, Names.named("scoped"));
    Key<com.google.common.base.Optional<String>> guavaScopedKey =
        Key.get(
            new TypeLiteral<com.google.common.base.Optional<String>>() {}, Names.named("scoped"));

    Injector injector =
        Guice.createInjector(
            stage,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("scoped")))
                    .setBinding()
                    .toProvider(scopedValue::get)
                    .in(customScope);
              }
            });

    Provider<java.util.Optional<String>> javaScopedProv = injector.getProvider(javaScopedKey);
    Provider<com.google.common.base.Optional<String>> guavaScopedProv =
        injector.getProvider(guavaScopedKey);
    assertThat(javaScopedProv.get()).hasValue("v1");
    customScope.values.clear();
    scopedValue.set(null);

    assertThat(javaScopedProv.get()).isEmpty();
    assertThat(guavaScopedProv.get().isPresent()).isFalse();
  }

  @Test
  public void testOptionalBinderOptionalProviders_customScopedErrorHopSources_development() {
    assertOptionalCustomScopedErrorHopSources(Stage.DEVELOPMENT);
  }

  @Test
  public void testOptionalBinderOptionalProviders_customScopedErrorHopSources_production() {
    assertOptionalCustomScopedErrorHopSources(Stage.PRODUCTION);
  }

  private static void assertOptionalCustomScopedErrorHopSources(Stage stage) {
    SimpleMapScope customScope = new SimpleMapScope();
    Key<java.util.Optional<LinkedErrorIface>> javaErrScopedKey =
        Key.get(new TypeLiteral<java.util.Optional<LinkedErrorIface>>() {});
    Injector injector =
        Guice.createInjector(
            stage,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(FailingScopedImpl.class).in(customScope);
                bind(LinkedErrorIface.class).to(FailingScopedImpl.class);
                OptionalBinder.newOptionalBinder(binder(), LinkedErrorIface.class);
              }
            });

    Provider<java.util.Optional<LinkedErrorIface>> provider =
        injector.getProvider(javaErrScopedKey);
    ProvisionException pe = assertThrows(ProvisionException.class, provider::get);

    assertThat(pe).hasMessageThat().contains("boom-in-scoped-ctor");
    assertThat(pe).hasMessageThat().contains("FailingScopedImpl");
    assertThat(pe).hasMessageThat().contains("LinkedErrorIface");
  }

  @Test
  public void
      testOptionalBinderOptionalProviders_withProvisionListener_invokesListenerOnEveryGet() {
    Key<java.util.Optional<String>> javaConstKey =
        Key.get(new TypeLiteral<java.util.Optional<String>>() {}, Names.named("const"));
    AtomicInteger listenerCalls = new AtomicInteger();
    Injector withListener =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("const")))
                    .setBinding()
                    .toInstance("const-val");
                bindListener(
                    Matchers.any(),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        if (provision.getBinding().getKey().equals(javaConstKey)) {
                          listenerCalls.incrementAndGet();
                        }
                        provision.provision();
                      }
                    });
              }
            });
    Provider<java.util.Optional<String>> listened = withListener.getProvider(javaConstKey);
    int before = listenerCalls.get();

    assertThat(listened.get()).hasValue("const-val");
    assertThat(listened.get()).hasValue("const-val");
    assertThat(listenerCalls.get() - before).isEqualTo(2);
  }

  @Test
  public void testConcurrentDirectProviders_linkedAndDirectSingleton() throws Exception {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(LookedUpIface.class).to(LookedUpImpl.class);
              }
            });
    Provider<LookedUpIface> linkedSingProv = injector.getProvider(LookedUpIface.class);
    Provider<LookedUpImpl> directSingProv = injector.getProvider(LookedUpImpl.class);

    List<LookedUpIface> results =
        runConcurrentlyCollecting(
            8,
            () -> {
              LookedUpIface first = linkedSingProv.get();
              for (int j = 0; j < 200; j++) {
                assertThat(linkedSingProv.get()).isSameInstanceAs(first);
                assertThat(directSingProv.get()).isSameInstanceAs(first);
              }
              return first;
            });

    LookedUpIface expected = results.get(0);
    for (LookedUpIface result : results) {
      assertThat(result).isSameInstanceAs(expected);
    }
  }

  @Test
  public void testConcurrentDirectProviders_linkedCustomScoped() throws Exception {
    SimpleMapScope customScope = new SimpleMapScope();
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(ReentrantImplB.class).in(customScope);
                bind(ReentrantIfaceB.class).to(ReentrantImplB.class);
              }
            });
    Provider<ReentrantIfaceB> linkedScopedProv = injector.getProvider(ReentrantIfaceB.class);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            assertThat(linkedScopedProv.get()).isNotNull();
          }
          return null;
        });
  }

  @Test
  public void testConcurrentDirectProviders_optionalBinderProviders() throws Exception {
    Key<java.util.Optional<OptionalDirectIface>> javaOptKey =
        Key.get(new TypeLiteral<java.util.Optional<OptionalDirectIface>>() {});
    Key<com.google.common.base.Optional<OptionalDirectIface>> guavaOptKey =
        Key.get(new TypeLiteral<com.google.common.base.Optional<OptionalDirectIface>>() {});
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                OptionalBinder.newOptionalBinder(binder(), OptionalDirectIface.class)
                    .setBinding()
                    .to(OptionalDirectImpl.class);
              }
            });
    Provider<java.util.Optional<OptionalDirectIface>> javaOptProv =
        injector.getProvider(javaOptKey);
    Provider<com.google.common.base.Optional<OptionalDirectIface>> guavaOptProv =
        injector.getProvider(guavaOptKey);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            OptionalDirectIface optVal = javaOptProv.get().get();
            assertThat(guavaOptProv.get().get()).isSameInstanceAs(optVal);
          }
          return null;
        });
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
                        bothHoldLocks.await(5, TimeUnit.SECONDS);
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
                        bothHoldLocks.await(5, TimeUnit.SECONDS);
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
      // Fresh threads enter ScopedDirectProvider with localContext == null (no enterContext()).
      Future<DeadlockIfaceA> fA = pool.submit(() -> providerARef.get().get());
      Future<DeadlockIfaceB> fB = pool.submit(() -> providerBRef.get().get());
      assertThat(fA.get(10, TimeUnit.SECONDS)).isNotNull();
      assertThat(fB.get(10, TimeUnit.SECONDS)).isNotNull();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void
      testSingletonScope_crossThreadDeadlock_foreignDependencyOwner_usesSingletonKeyRawType()
          throws Exception {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    CountDownLatch aLocked = new CountDownLatch(1);
    CountDownLatch bAboutToWaitOnA = new CountDownLatch(1);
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
                      aLocked.countDown();
                      try {
                        assertThat(bAboutToWaitOnA.await(5, TimeUnit.SECONDS)).isTrue();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      }
                      // Wait until Thread B is parked inside Lock(DeadlockIfaceA) so Thread A
                      // deterministically detects the cycle inside rawSingletonBRef.get().get().
                      Thread threadB = threadBRef.get();
                      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                      while (threadB.getState() != Thread.State.WAITING
                          && System.nanoTime() < deadlineNanos) {
                        Thread.onSpinWait();
                      }
                      assertThat(threadB.getState()).isEqualTo(Thread.State.WAITING);
                      injectorRef
                          .get()
                          .getInstance(Key.get(DeadlockIfaceB.class, Names.named("outer")));
                      return () -> "a";
                    })
                    .in(Singleton.class);
                bind(DeadlockConcreteB.class)
                    .toProvider(() -> {
                      threadBRef.set(Thread.currentThread());
                      try {
                        assertThat(aLocked.await(5, TimeUnit.SECONDS)).isTrue();
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                      }
                      bAboutToWaitOnA.countDown();
                      return new DeadlockConcreteB(providerARef.get().get());
                    })
                    .in(capturingSingletonScope);
                bind(DeadlockIfaceB.class).toInstance(() -> "b");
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
      Future<?> unusedFutureB = pool.submit(() -> injector.getInstance(DeadlockConcreteB.class));
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> fA.get(10, TimeUnit.SECONDS));
      assertThat(failure).hasCauseThat().isInstanceOf(ProvisionException.class);
      assertThat(failure.getCause()).hasMessageThat().contains("DeadlockConcreteB");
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
    Injector childWithDisabledProxies =
        parent.createChildInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                bind(Key.get(LinkedCustomCycleIface.class, Names.named("childLinked")))
                    .to(LinkedCustomCycleImpl.class);
              }
            });

    Provider<LinkedCustomCycleIface> childProvider =
        childWithDisabledProxies.getProvider(
            Key.get(LinkedCustomCycleIface.class, Names.named("childLinked")));
    ProvisionException failure = assertThrows(ProvisionException.class, childProvider::get);
    assertThat(failure).hasMessageThat().contains("[Guice/CircularProxyDisabled]");
    assertThat(failure).hasMessageThat().contains("circular dependencies are disabled");
  }

  @Test
  public void testForCustomScope_linkedInterfaceWithCircularProxiesEnabled_allowsCircularProxy() {
    SimpleMapScope customScope = new SimpleMapScope();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(LinkedCustomCycleImpl.class).in(customScope);
                bind(LinkedCustomCycleIface.class).to(LinkedCustomCycleImpl.class);
              }
            });

    LinkedCustomCycleIface instance = injector.getProvider(LinkedCustomCycleIface.class).get();
    assertThat(instance.ping()).isEqualTo("impl");
  }

  @Test
  public void testDelegatingProvider_sixHopChainError_preservesAllHopSources() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                binder().disableCircularProxies();
                Key<String> hop5 = Key.get(String.class, Names.named("hop5"));
                Key<String> hop4 = Key.get(String.class, Names.named("hop4"));
                Key<String> hop3 = Key.get(String.class, Names.named("hop3"));
                Key<String> hop2 = Key.get(String.class, Names.named("hop2"));
                Key<String> hop1 = Key.get(String.class, Names.named("hop1"));
                Key<String> hop0 = Key.get(String.class, Names.named("hop0"));
                bind(hop5)
                    .toProvider(() -> {
                      throw new IllegalStateException("six-hop-boom");
                    });
                bind(hop4).to(hop5);
                bind(hop3).to(hop4);
                bind(hop2).to(hop3);
                bind(hop1).to(hop2);
                bind(hop0).to(hop1);
              }
            });

    Provider<String> provider = injector.getProvider(Key.get(String.class, Names.named("hop0")));
    ProvisionException pe = assertThrows(ProvisionException.class, provider::get);
    assertThat(pe).hasMessageThat().contains("six-hop-boom");
    for (int i = 0; i <= 5; i++) {
      assertThat(pe).hasMessageThat().contains("hop" + i);
    }
  }

  @Test
  public void testDelegatingProvider_overMaxDelegationHops_fallsBackSafely() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Key<String> cur = Key.get(String.class, Names.named("deep0"));
                bind(cur).toInstance("deep-ok");
                for (int i = 1; i <= 34; i++) {
                  Key<String> next = Key.get(String.class, Names.named("deep" + i));
                  bind(next).to(cur);
                  cur = next;
                }
              }
            });

    assertThat(injector.getProvider(Key.get(String.class, Names.named("deep34"))).get())
        .isEqualTo("deep-ok");
  }

  private static void runConcurrently(int threads, Callable<Void> worker) throws Exception {
    List<Void> unused = runConcurrentlyCollecting(threads, worker);
  }

  private static <T> List<T> runConcurrentlyCollecting(int threads, Callable<T> worker)
      throws Exception {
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
        results.add(future.get());
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  @Retention(RetentionPolicy.RUNTIME)
  private @interface Nullable {}

  interface ProvidedType {
    String label();
  }

  static final class ProvidedImplA implements ProvidedType {
    @Override
    public String label() {
      return "A";
    }
  }

  static final class ProvidedImplB implements ProvidedType {
    @Override
    public String label() {
      return "B";
    }
  }

  @ProvidedBy(DynamicProvidedByProvider.class)
  interface ProvidedByTarget {
    String label();
  }

  static final class ProvidedByImplA implements ProvidedByTarget {
    @Override
    public String label() {
      return "PBA";
    }
  }

  static final class ProvidedByImplB implements ProvidedByTarget {
    @Override
    public String label() {
      return "PBB";
    }
  }

  @Singleton
  static final class DynamicProvidedByProvider implements Provider<Object> {
    final AtomicReference<Object> next = new AtomicReference<>(new ProvidedByImplA());

    @Override
    public Object get() {
      return next.get();
    }
  }

  @Singleton
  static final class SingletonBoundProvider implements Provider<ProvidedType> {
    final AtomicInteger calls = new AtomicInteger();

    @Override
    public ProvidedType get() {
      return (calls.incrementAndGet() % 2 == 1) ? new ProvidedImplA() : new ProvidedImplB();
    }
  }

  static final class NullableProvidedTypeHolder {
    @Inject @Nullable ProvidedType value;
  }

  static final class NonNullProvidedTypeHolder {
    @Inject ProvidedType value;
  }

  @Test
  @SuppressWarnings({
    "rawtypes",
    "unchecked"
  }) // deliberately binds raw Provider to test type checks
  public void
      testProviderInternalFactory_monomorphicAndPolymorphicCache_returnsValidatedInstances() {
    AtomicReference<Object> rawReturn = new AtomicReference<>(new ProvidedImplA());
    Provider rawProvider = rawReturn::get;
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ProvidedType.class).toProvider(rawProvider);
              }
            });
    Provider<ProvidedType> p = injector.getProvider(ProvidedType.class);

    assertThat(p.get().label()).isEqualTo("A");
    assertThat(p.get().label()).isEqualTo("A");
    rawReturn.set(new ProvidedImplB());
    assertThat(p.get().label()).isEqualTo("B");
    assertThat(p.get().label()).isEqualTo("B");
    rawReturn.set(new ProvidedImplA());
    assertThat(p.get().label()).isEqualTo("A");
  }

  @Test
  @SuppressWarnings({
    "rawtypes",
    "unchecked"
  }) // deliberately binds raw Provider to test nullability
  public void testProviderInternalFactory_nullReturn_nullableReceivesNull() {
    Provider nullRawProvider = () -> null;
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ProvidedType.class).toProvider(nullRawProvider);
              }
            });

    assertThat(injector.getInstance(NullableProvidedTypeHolder.class).value).isNull();
  }

  @Test
  @SuppressWarnings({
    "rawtypes",
    "unchecked"
  }) // deliberately binds raw Provider to test nullability
  public void testProviderInternalFactory_nullReturn_nonNullableThrowsProvisionException() {
    Provider nullRawProvider = () -> null;
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ProvidedType.class).toProvider(nullRawProvider);
              }
            });

    ProvisionException nullErr =
        assertThrows(
            ProvisionException.class, () -> injector.getInstance(NonNullProvidedTypeHolder.class));
    assertThat(nullErr).hasMessageThat().contains("null returned by binding");
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"}) // deliberately binds mismatched raw Provider
  public void testProviderInternalFactory_wrongReturnType_throwsClassCastProvisionException() {
    Provider badRawProvider = () -> "not-a-ProvidedType";
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ProvidedType.class).toProvider(badRawProvider);
              }
            });
    Provider<ProvidedType> p = injector.getProvider(ProvidedType.class);

    ProvisionException badCast = assertThrows(ProvisionException.class, p::get);
    assertThat(badCast).hasCauseThat().isInstanceOf(ClassCastException.class);
  }

  @Test
  public void testProviderInternalFactory_objectBinding_returnsProvidedInstance() {
    Key<Object> objKey = Key.get(Object.class, Names.named("obj"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(objKey).toProvider(() -> "hello");
              }
            });

    assertThat(injector.getInstance(objKey)).isEqualTo("hello");
  }

  @Test
  public void testProviderInternalFactory_exactConcreteTypeBinding_returnsProvidedInstance() {
    Key<String> exactKey = Key.get(String.class, Names.named("exact"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(exactKey).toProvider(() -> "exact");
              }
            });

    assertThat(injector.getInstance(exactKey)).isEqualTo("exact");
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"}) // deliberately binds raw Provider to test validation
  public void testProviderInternalFactory_withProvisionListener_firesListenerOnValidReturn() {
    AtomicReference<Object> listenedReturn = new AtomicReference<>(new ProvidedImplA());
    Provider listenedRawProvider = listenedReturn::get;
    AtomicInteger listenerHits = new AtomicInteger();
    Key<ProvidedType> listenedKey = Key.get(ProvidedType.class, Names.named("listened"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(listenedKey).toProvider(listenedRawProvider);
                bindListener(
                    binding -> binding.getKey().equals(listenedKey),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        listenerHits.incrementAndGet();
                        provision.provision();
                      }
                    });
              }
            });
    Provider<ProvidedType> listenedP = injector.getProvider(listenedKey);

    assertThat(listenedP.get().label()).isEqualTo("A");
    listenedReturn.set(new ProvidedImplB());
    assertThat(listenedP.get().label()).isEqualTo("B");
    assertThat(listenerHits.get()).isEqualTo(2);
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"}) // deliberately binds mismatched raw Provider
  public void
      testProviderInternalFactory_withProvisionListener_wrongReturnTypeThrowsAndFiresListener() {
    Provider badListenedRawProvider = () -> "bad-listened";
    AtomicInteger listenerHits = new AtomicInteger();
    Key<ProvidedType> listenedKey = Key.get(ProvidedType.class, Names.named("listened-bad"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(listenedKey).toProvider(badListenedRawProvider);
                bindListener(
                    binding -> binding.getKey().equals(listenedKey),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        listenerHits.incrementAndGet();
                        provision.provision();
                      }
                    });
              }
            });
    Provider<ProvidedType> listenedP = injector.getProvider(listenedKey);

    ProvisionException listenedBadCast = assertThrows(ProvisionException.class, listenedP::get);
    assertThat(listenedBadCast).hasCauseThat().isInstanceOf(ClassCastException.class);
    assertThat(listenerHits.get()).isEqualTo(1);
  }

  interface CircularProvidedIface {
    String ping();
  }

  static final class CircularProvidedHelper {
    final CircularProvidedIface self;

    @Inject
    CircularProvidedHelper(CircularProvidedIface self) {
      this.self = self;
    }
  }

  @Test
  public void testProviderInternalFactory_circularProxyWithoutProvisionListeners_breaksCycle() {
    AtomicReference<Injector> injectorRef = new AtomicReference<>();
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(CircularProvidedIface.class)
                    .toProvider(() -> {
                      CircularProvidedHelper helper =
                          injectorRef.get().getInstance(CircularProvidedHelper.class);
                      return new CircularProvidedIface() {
                        @Override
                        public String ping() {
                          return "pong:" + (helper.self != null);
                        }
                      };
                    });
              }
            });
    injectorRef.set(injector);

    CircularProvidedIface instance = injector.getInstance(CircularProvidedIface.class);
    assertThat(instance.ping()).isEqualTo("pong:true");
  }

  @Test
  public void testBoundProviderFactory_singletonProvider_validatesPolymorphicResults() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ProvidedType.class)
                    .annotatedWith(Names.named("bound"))
                    .toProvider(SingletonBoundProvider.class);
              }
            });
    Provider<ProvidedType> boundP =
        injector.getProvider(Key.get(ProvidedType.class, Names.named("bound")));

    assertThat(boundP.get().label()).isEqualTo("A");
    assertThat(boundP.get().label()).isEqualTo("B");
    assertThat(boundP.get().label()).isEqualTo("A");
    assertThat(injector.getInstance(SingletonBoundProvider.class).calls.get()).isEqualTo(3);
  }

  @Test
  public void testProvidedByInternalFactory_monomorphicAndPolymorphic_validatesInstances() {
    Injector injector = Guice.createInjector(Stage.DEVELOPMENT);
    DynamicProvidedByProvider pbProvider = injector.getInstance(DynamicProvidedByProvider.class);
    Provider<ProvidedByTarget> pb = injector.getProvider(ProvidedByTarget.class);

    assertThat(pb.get().label()).isEqualTo("PBA");
    assertThat(pb.get().label()).isEqualTo("PBA");
    pbProvider.next.set(new ProvidedByImplB());
    assertThat(pb.get().label()).isEqualTo("PBB");
  }

  @Test
  public void testProvidedByInternalFactory_nullReturn_returnsNull() {
    Injector injector = Guice.createInjector(Stage.DEVELOPMENT);
    DynamicProvidedByProvider pbProvider = injector.getInstance(DynamicProvidedByProvider.class);
    Provider<ProvidedByTarget> pb = injector.getProvider(ProvidedByTarget.class);
    pbProvider.next.set(null);

    assertThat(pb.get()).isNull();
  }

  @Test
  public void testProvidedByInternalFactory_wrongReturnType_throwsSubtypeNotProvided() {
    Injector injector = Guice.createInjector(Stage.DEVELOPMENT);
    DynamicProvidedByProvider pbProvider = injector.getInstance(DynamicProvidedByProvider.class);
    Provider<ProvidedByTarget> pb = injector.getProvider(ProvidedByTarget.class);
    pbProvider.next.set("not-a-ProvidedByTarget");

    ProvisionException subtypeErr = assertThrows(ProvisionException.class, pb::get);
    assertThat(subtypeErr).hasMessageThat().contains("[Guice/SubtypeNotProvided]");
    assertThat(subtypeErr).hasMessageThat().contains("doesn't provide instances of");
  }

  static final class DirectLookupProviderHolder {
    @Inject
    @Named("lookup-const")
    Provider<CharSequence> constProvider;

    @Inject
    @Named("lookup-direct-singleton")
    Provider<LookedUpImpl> directSingletonProvider;

    @Inject
    @Named("lookup-linked-singleton")
    Provider<LookedUpIface> linkedSingletonProvider;
  }

  static final class NonNullLookupStringHolder {
    @Inject
    @Named("lookup-null-singleton")
    String value;
  }

  static final class NullableLookupStringHolder {
    @Inject
    @Nullable
    @Named("lookup-null-singleton")
    String value;
  }

  @Test
  public void testProviderLookup_getInitializedLookupDelegate_nonLookupProvider_returnsNull() {
    Provider<String> plainProvider = () -> "plain";

    assertThat(
            ProviderLookup.getInitializedLookupDelegate(
                GuiceInternal.GUICE_INTERNAL, plainProvider))
        .isNull();
  }

  @Test
  public void testProviderLookup_getInitializedLookupDelegate_uninitialized_returnsNull() {
    ProviderLookup<String> uninitialized = new ProviderLookup<>("src1", Key.get(String.class));

    assertThat(
            ProviderLookup.getInitializedLookupDelegate(
                GuiceInternal.GUICE_INTERNAL, uninitialized.getProvider()))
        .isNull();
  }

  @Test
  public void
      testProviderLookup_getInitializedLookupDelegate_chainedLookup_resolvesOnlyAfterInnerInit() {
    Provider<String> plainProvider = () -> "plain";
    ProviderLookup<String> uninitialized = new ProviderLookup<>("src1", Key.get(String.class));
    ProviderLookup<String> outer = new ProviderLookup<>("src2", Key.get(String.class));
    outer.initializeDelegate(uninitialized.getProvider());

    assertThat(
            ProviderLookup.getInitializedLookupDelegate(
                GuiceInternal.GUICE_INTERNAL, outer.getProvider()))
        .isNull();

    uninitialized.initializeDelegate(plainProvider);
    assertThat(
            ProviderLookup.getInitializedLookupDelegate(
                GuiceInternal.GUICE_INTERNAL, outer.getProvider()))
        .isSameInstanceAs(plainProvider);
  }

  @Test
  public void testProviderLookup_getInitializedLookupDelegate_cyclicChain_returnsNull() {
    ProviderLookup<String> cycleA = new ProviderLookup<>("cycleA", Key.get(String.class));
    ProviderLookup<String> cycleB = new ProviderLookup<>("cycleB", Key.get(String.class));
    cycleA.initializeDelegate(cycleB.getProvider());
    cycleB.initializeDelegate(cycleA.getProvider());

    assertThat(
            ProviderLookup.getInitializedLookupDelegate(
                GuiceInternal.GUICE_INTERNAL, cycleA.getProvider()))
        .isNull();
  }

  @Test
  public void testConstantProviderLookup_preInitGet_throwsIllegalStateException() {
    Key<String> constKey = Key.get(String.class, Names.named("const"));
    Key<CharSequence> constAliasKey = Key.get(CharSequence.class, Names.named("lookup-const"));
    AtomicReference<Provider<String>> capturedLookup = new AtomicReference<>();

    Guice.createInjector(
        Stage.PRODUCTION,
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(constKey).toInstance("const-val");
            Provider<String> constLookup = getProvider(constKey);
            capturedLookup.set(constLookup);

            assertThrows(IllegalStateException.class, constLookup::get);
            bind(constAliasKey).toProvider(constLookup);
          }
        });

    assertThat(capturedLookup.get().get()).isEqualTo("const-val");
  }

  @Test
  public void testConstantProviderLookup_spiDependencies_reportsProviderDependency() {
    Key<String> constKey = Key.get(String.class, Names.named("const"));
    AtomicReference<Provider<String>> capturedLookup = new AtomicReference<>();

    Guice.createInjector(
        Stage.PRODUCTION,
        new AbstractModule() {
          @Override
          protected void configure() {
            bind(constKey).toInstance("const-val");
            Provider<String> constLookup = getProvider(constKey);
            capturedLookup.set(constLookup);
          }
        });

    assertThat(((ProviderWithDependencies<?>) capturedLookup.get()).getDependencies())
        .containsExactly(
            Dependency.get(Key.get(new TypeLiteral<Provider<String>>() {}, Names.named("const"))));
  }

  @Test
  public void testConstantProviderLookup_makeProviderWithDependency_unwrapsAndPreservesToString() {
    Key<CharSequence> constAliasKey = Key.get(CharSequence.class, Names.named("lookup-dep-const"));
    Injector prodInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("const")).toInstance("dep-const-val");
                bind(constAliasKey)
                    .toProvider(getProvider(Key.get(String.class, Names.named("const"))));
              }
            });

    InternalFactory<?> factory =
        ((BindingImpl<?>) prodInjector.getBinding(constAliasKey)).getInternalFactory();
    Provider<?> depProvider =
        factory.makeProvider((InjectorImpl) prodInjector, Dependency.get(constAliasKey));

    assertThat(depProvider.get()).isEqualTo("dep-const-val");
    assertThat(depProvider.toString()).isEqualTo(factory.toString());
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(depProvider).isInstanceOf(InternalFactory.InstanceProvider.class);
    }
  }

  @Test
  public void testConstantProviderLookup_chainedDelegatingSingleton_devStage_unwrapsAfterInit() {
    Key<LookedUpIface> aliasKey =
        Key.get(LookedUpIface.class, Names.named("dev-linked-singleton-alias"));
    Injector devInjector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(LookedUpIface.class).to(LookedUpImpl.class);
                bind(aliasKey).toProvider(getProvider(LookedUpIface.class));
              }
            });

    Provider<LookedUpIface> beforeInit = devInjector.getProvider(aliasKey);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(beforeInit).isNotInstanceOf(InternalFactory.InstanceProvider.class);
    }

    LookedUpIface resolved = beforeInit.get();
    assertThat(resolved).isSameInstanceAs(devInjector.getInstance(LookedUpImpl.class));

    InternalFactory<?> aliasFactory =
        ((BindingImpl<?>) devInjector.getBinding(aliasKey)).getInternalFactory();
    Provider<?> afterInit = aliasFactory.makeProviderForKey((InjectorImpl) devInjector, aliasKey);
    assertThat(afterInit.get()).isSameInstanceAs(resolved);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(afterInit).isInstanceOf(InternalFactory.InstanceProvider.class);
    }
  }

  @Test
  public void testConstantProviderLookup_constantAndSingletonTargets_unwrapToInstanceProvider() {
    Key<CharSequence> constAliasKey = Key.get(CharSequence.class, Names.named("lookup-const"));
    Key<LookedUpImpl> directSingAliasKey =
        Key.get(LookedUpImpl.class, Names.named("lookup-direct-singleton"));
    Key<LookedUpIface> linkedSingAliasKey =
        Key.get(LookedUpIface.class, Names.named("lookup-linked-singleton"));

    Injector prodInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("const")).toInstance("const-val");
                bind(LookedUpIface.class).to(LookedUpImpl.class);
                bind(constAliasKey)
                    .toProvider(getProvider(Key.get(String.class, Names.named("const"))));
                bind(directSingAliasKey).toProvider(getProvider(LookedUpImpl.class));
                bind(linkedSingAliasKey).toProvider(getProvider(LookedUpIface.class));
              }
            });

    LookedUpImpl expectedSingleton = prodInjector.getInstance(LookedUpImpl.class);
    Provider<CharSequence> constP = prodInjector.getProvider(constAliasKey);
    Provider<LookedUpImpl> directSingP = prodInjector.getProvider(directSingAliasKey);
    Provider<LookedUpIface> linkedSingP = prodInjector.getProvider(linkedSingAliasKey);
    DirectLookupProviderHolder holder = prodInjector.getInstance(DirectLookupProviderHolder.class);

    assertThat(constP.get().toString()).isEqualTo("const-val");
    assertThat(directSingP.get()).isSameInstanceAs(expectedSingleton);
    assertThat(linkedSingP.get()).isSameInstanceAs(expectedSingleton);
    assertThat(holder.constProvider.get().toString()).isEqualTo("const-val");
    assertThat(holder.directSingletonProvider.get()).isSameInstanceAs(expectedSingleton);
    assertThat(holder.linkedSingletonProvider.get()).isSameInstanceAs(expectedSingleton);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(constP).isInstanceOf(InternalFactory.InstanceProvider.class);
      assertThat(directSingP).isInstanceOf(InternalFactory.InstanceProvider.class);
      assertThat(linkedSingP).isInstanceOf(InternalFactory.InstanceProvider.class);
      assertThat(holder.constProvider).isInstanceOf(InternalFactory.InstanceProvider.class);
      assertThat(holder.directSingletonProvider)
          .isInstanceOf(InternalFactory.InstanceProvider.class);
      assertThat(holder.linkedSingletonProvider)
          .isInstanceOf(InternalFactory.InstanceProvider.class);
    }
  }

  @Test
  public void testConstantProviderLookup_withProvisionListener_doesNotBypassListener() {
    Key<CharSequence> listenedAliasKey =
        Key.get(CharSequence.class, Names.named("lookup-listened"));
    AtomicInteger listenerHits = new AtomicInteger();
    Injector prodInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("const")).toInstance("const-val");
                bind(listenedAliasKey)
                    .toProvider(getProvider(Key.get(String.class, Names.named("const"))));
                bindListener(
                    binding -> binding.getKey().equals(listenedAliasKey),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        listenerHits.incrementAndGet();
                        provision.provision();
                      }
                    });
              }
            });
    Provider<CharSequence> listenedP = prodInjector.getProvider(listenedAliasKey);

    assertThat(listenedP.get().toString()).isEqualTo("const-val");
    assertThat(listenedP.get().toString()).isEqualTo("const-val");
    assertThat(listenerHits.get()).isEqualTo(2);
  }

  @Test
  public void testConstantProviderLookup_nullSingleton_nullableReceivesNull() {
    Key<String> nullSingKey = Key.get(String.class, Names.named("null-singleton"));
    Key<String> nullSingAliasKey = Key.get(String.class, Names.named("lookup-null-singleton"));
    Injector prodInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(nullSingKey).toProvider(Providers.of(null)).in(Scopes.SINGLETON);
                bind(nullSingAliasKey).toProvider(getProvider(nullSingKey));
              }
            });

    assertThat(prodInjector.getInstance(NullableLookupStringHolder.class).value).isNull();
  }

  @Test
  public void testConstantProviderLookup_nullSingleton_nonNullableThrows() {
    Key<String> nullSingKey = Key.get(String.class, Names.named("null-singleton"));
    Key<String> nullSingAliasKey = Key.get(String.class, Names.named("lookup-null-singleton"));
    Injector prodInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(nullSingKey).toProvider(Providers.of(null)).in(Scopes.SINGLETON);
                bind(nullSingAliasKey).toProvider(getProvider(nullSingKey));
              }
            });

    ProvisionException nullErr =
        assertThrows(
            ProvisionException.class,
            () -> prodInjector.getInstance(NonNullLookupStringHolder.class));
    assertThat(nullErr).hasMessageThat().contains("null returned by binding");
  }

  @Test
  public void testConstantProviderLookup_wrongReturnType_throwsClassCastProvisionException() {
    Key<CharSequence> wrongTypeAliasKey =
        Key.get(CharSequence.class, Names.named("lookup-wrong-type"));
    Injector prodInjector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(Object.class).annotatedWith(Names.named("not-seq")).toInstance(42);
                Provider<Object> badLookup =
                    getProvider(Key.get(Object.class, Names.named("not-seq")));
                @SuppressWarnings({"rawtypes", "unchecked"}) // intentionally mismatched Provider
                Provider<CharSequence> rawBadLookup = (Provider) badLookup;
                bind(wrongTypeAliasKey).toProvider(rawBadLookup);
              }
            });

    ProvisionException wrongTypeErr =
        assertThrows(ProvisionException.class, () -> prodInjector.getInstance(wrongTypeAliasKey));
    assertThat(wrongTypeErr).hasCauseThat().isInstanceOf(ClassCastException.class);
  }

  @Test
  public void
      testConstantProviderLookup_childLookupOfUninitializedParentSingleton_unwrapsAfterInit() {
    Key<LookedUpImpl> childAliasKey =
        Key.get(LookedUpImpl.class, Names.named("child-parent-singleton"));
    Injector devParent = Guice.createInjector(Stage.DEVELOPMENT);
    Injector devChild =
        devParent.createChildInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(childAliasKey).toProvider(getProvider(LookedUpImpl.class));
              }
            });

    Provider<LookedUpImpl> childBeforeInit = devChild.getProvider(childAliasKey);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(childBeforeInit).isNotInstanceOf(InternalFactory.InstanceProvider.class);
    }

    LookedUpImpl lazySingleton = childBeforeInit.get();
    assertThat(lazySingleton).isSameInstanceAs(devParent.getInstance(LookedUpImpl.class));

    InternalFactory<?> childFactory =
        ((BindingImpl<?>) devChild.getBinding(childAliasKey)).getInternalFactory();
    Provider<?> childAfterInit =
        childFactory.makeProviderForKey((InjectorImpl) devChild, childAliasKey);
    assertThat(childAfterInit.get()).isSameInstanceAs(lazySingleton);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(childAfterInit).isInstanceOf(InternalFactory.InstanceProvider.class);
    }
  }

  @Test
  public void testConcurrent_providerInternalFactory_polymorphicValidation() throws Exception {
    AtomicInteger toggle = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(ProvidedType.class)
                    .toProvider(() ->
                        (toggle.incrementAndGet() & 1) == 0
                            ? new ProvidedImplA()
                            : new ProvidedImplB());
              }
            });
    Provider<ProvidedType> polyProvider = injector.getProvider(ProvidedType.class);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            assertThat(polyProvider.get().label()).isAnyOf("A", "B");
          }
          return null;
        });
  }

  @Test
  public void testConcurrent_providedByInternalFactory_polymorphicValidation() throws Exception {
    Injector injector = Guice.createInjector(Stage.PRODUCTION);
    Provider<ProvidedByTarget> providedByProvider = injector.getProvider(ProvidedByTarget.class);
    DynamicProvidedByProvider dynamicPb = injector.getInstance(DynamicProvidedByProvider.class);
    AtomicInteger step = new AtomicInteger();

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            dynamicPb.next.set(
                (step.incrementAndGet() & 1) == 0 ? new ProvidedByImplA() : new ProvidedByImplB());
            assertThat(providedByProvider.get().label()).isAnyOf("PBA", "PBB");
          }
          return null;
        });
  }

  @Test
  public void testConcurrent_constantProviderLookup_singletonUnwrap() throws Exception {
    Key<LookedUpIface> linkedSingAliasKey =
        Key.get(LookedUpIface.class, Names.named("conc-linked-sing"));
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(LookedUpIface.class).to(LookedUpImpl.class);
                bind(linkedSingAliasKey).toProvider(getProvider(LookedUpIface.class));
              }
            });
    Provider<LookedUpIface> lookupSingProvider = injector.getProvider(linkedSingAliasKey);
    LookedUpImpl expectedSing = injector.getInstance(LookedUpImpl.class);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            assertThat(lookupSingProvider.get()).isSameInstanceAs(expectedSing);
          }
          return null;
        });
  }

  interface InvariantService {}

  @Singleton
  static final class SingletonServiceA implements InvariantService {
    @Inject
    SingletonServiceA() {}
  }

  @Singleton
  static final class SingletonServiceB implements InvariantService {
    @Inject
    SingletonServiceB() {}
  }

  static final class UnscopedOptionalHolder {
    final java.util.Optional<InvariantService> javaOpt;
    final com.google.common.base.Optional<InvariantService> guavaOpt;
    final Map<String, InvariantService> map;
    final Set<InvariantService> set;

    @Inject
    UnscopedOptionalHolder(
        java.util.Optional<InvariantService> javaOpt,
        com.google.common.base.Optional<InvariantService> guavaOpt,
        Map<String, InvariantService> map,
        Set<InvariantService> set) {
      this.javaOpt = javaOpt;
      this.guavaOpt = guavaOpt;
      this.map = map;
      this.set = set;
    }
  }

  private static Injector createInvariantSingletonCollectionsInjector() {
    return Guice.createInjector(
        Stage.DEVELOPMENT,
        new AbstractModule() {
          @Override
          protected void configure() {
            MapBinder<String, InvariantService> mapBinder =
                MapBinder.newMapBinder(binder(), String.class, InvariantService.class);
            mapBinder.permitDuplicates();
            mapBinder.addBinding("a").to(SingletonServiceA.class);
            mapBinder.addBinding("b").to(SingletonServiceB.class);
            mapBinder.addBinding("a").to(SingletonServiceB.class);

            Multibinder<InvariantService> setBinder =
                Multibinder.newSetBinder(binder(), InvariantService.class);
            setBinder.addBinding().to(SingletonServiceA.class);
            setBinder.addBinding().to(SingletonServiceB.class);

            OptionalBinder.newOptionalBinder(
                binder(), Key.get(new TypeLiteral<Set<InvariantService>>() {}));
          }
        });
  }

  private static Injector createCleanSingletonCollectionsInjector() {
    return Guice.createInjector(
        Stage.DEVELOPMENT,
        new AbstractModule() {
          @Override
          protected void configure() {
            MapBinder<String, InvariantService> cleanMap =
                MapBinder.newMapBinder(binder(), String.class, InvariantService.class);
            cleanMap.addBinding("a").to(SingletonServiceA.class);
            cleanMap.addBinding("b").to(SingletonServiceB.class);

            Multibinder<InvariantService> cleanSet =
                Multibinder.newSetBinder(binder(), InvariantService.class);
            cleanSet.addBinding().to(SingletonServiceA.class);

            OptionalBinder.newOptionalBinder(binder(), InvariantService.class)
                .setBinding()
                .to(SingletonServiceA.class);
          }
        });
  }

  private static Module newToolStageBinderModule() {
    return new AbstractModule() {
      @Override
      protected void configure() {
        MapBinder<String, String> mb = MapBinder.newMapBinder(binder(), String.class, String.class);
        mb.permitDuplicates();
        mb.addBinding("k").toInstance("v");
        Multibinder.newSetBinder(binder(), String.class).addBinding().toInstance("e");
        OptionalBinder.newOptionalBinder(binder(), String.class).setBinding().toInstance("o");
      }
    };
  }

  @Test
  public void testInvariantMultimap_singletonElements_returnsExpectedEntries() {
    Injector injector = createInvariantSingletonCollectionsInjector();
    Provider<Map<String, Set<InvariantService>>> mmProv =
        injector.getProvider(Key.get(new TypeLiteral<Map<String, Set<InvariantService>>>() {}));

    Map<String, Set<InvariantService>> mm1 = mmProv.get();
    Map<String, Set<InvariantService>> mm2 = mmProv.get();

    assertThat(mm1).isEqualTo(mm2);
    assertThat(mm1.get("a")).hasSize(2);
    assertThat(mm1.get("b")).hasSize(1);
  }

  @Test
  public void testInvariantMultimap_singletonElements_cachesInstanceWithoutMethodHandles() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Injector injector = createInvariantSingletonCollectionsInjector();
    Provider<Map<String, Set<InvariantService>>> mmProv =
        injector.getProvider(Key.get(new TypeLiteral<Map<String, Set<InvariantService>>>() {}));

    assertThat(mmProv.get()).isSameInstanceAs(mmProv.get());
  }

  @Test
  public void testInvariantSet_singletonElements_returnsEqualSetsAndCachesWithoutMethodHandles() {
    Injector injector = createInvariantSingletonCollectionsInjector();
    Provider<Set<InvariantService>> setProv =
        injector.getProvider(Key.get(new TypeLiteral<Set<InvariantService>>() {}));

    Set<InvariantService> s1 = setProv.get();
    Set<InvariantService> s2 = setProv.get();

    assertThat(s2).isEqualTo(s1);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(s2).isSameInstanceAs(s1);
    }
  }

  @Test
  public void testInvariantSetWildcard_sharesSetWithExactType() {
    Injector injector = createInvariantSingletonCollectionsInjector();
    Provider<Set<InvariantService>> setProv =
        injector.getProvider(Key.get(new TypeLiteral<Set<InvariantService>>() {}));
    Provider<Set<? extends InvariantService>> extSetProv =
        injector.getProvider(Key.get(new TypeLiteral<Set<? extends InvariantService>>() {}));

    Set<InvariantService> exact = setProv.get();
    Set<? extends InvariantService> wildcard = extSetProv.get();

    assertThat(wildcard).isEqualTo(exact);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(wildcard).isSameInstanceAs(exact);
    }
  }

  @Test
  public void testInvariantOptionalNestedSet_cachesInvariantSet() {
    Injector injector = createInvariantSingletonCollectionsInjector();
    Set<InvariantService> expectedSet =
        injector.getProvider(Key.get(new TypeLiteral<Set<InvariantService>>() {})).get();
    Provider<java.util.Optional<Set<InvariantService>>> nestedOptProv =
        injector.getProvider(
            Key.get(new TypeLiteral<java.util.Optional<Set<InvariantService>>>() {}));

    java.util.Optional<Set<InvariantService>> optSet1 = nestedOptProv.get();
    java.util.Optional<Set<InvariantService>> optSet2 = nestedOptProv.get();

    assertThat(optSet1).hasValue(expectedSet);
    assertThat(optSet2).hasValue(expectedSet);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(optSet1).isSameInstanceAs(optSet2);
    }
  }

  @Test
  public void testInvariantSetJakartaProviders_usesInstanceProviderWithoutMethodHandles() {
    Injector injector = createInvariantSingletonCollectionsInjector();
    Key<Collection<jakarta.inject.Provider<InvariantService>>> setJakartaProvidersKey =
        Key.get(new TypeLiteral<Collection<jakarta.inject.Provider<InvariantService>>>() {});

    Provider<Collection<jakarta.inject.Provider<InvariantService>>> provider =
        injector.getProvider(setJakartaProvidersKey);

    assertThat(provider.get()).hasSize(2);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(provider).isInstanceOf(InternalFactory.InstanceProvider.class);
    }
  }

  @Test
  public void testUnscopedMapBinder_neverCaches() {
    AtomicInteger unscopedCounter = new AtomicInteger();
    Key<Map<String, Integer>> unscopedMapKey =
        Key.get(new TypeLiteral<Map<String, Integer>>() {}, Names.named("unscoped"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(
                        binder(), String.class, Integer.class, Names.named("unscoped"))
                    .addBinding("u")
                    .toProvider(unscopedCounter::incrementAndGet);
              }
            });
    Provider<Map<String, Integer>> unscopedMapProv = injector.getProvider(unscopedMapKey);

    assertThat(unscopedMapProv.get().get("u")).isNotEqualTo(unscopedMapProv.get().get("u"));
  }

  @Test
  public void testUnscopedSize1Multibinder_neverCaches() {
    AtomicInteger unscopedCounter = new AtomicInteger();
    Key<Set<Integer>> size1Key = Key.get(new TypeLiteral<Set<Integer>>() {}, Names.named("size1"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), Integer.class, Names.named("size1"))
                    .addBinding()
                    .toProvider(unscopedCounter::incrementAndGet);
              }
            });
    Provider<Set<Integer>> size1Prov = injector.getProvider(size1Key);

    assertThat(size1Prov.get()).isNotEqualTo(size1Prov.get());
  }

  @Test
  public void testUnscopedSize2Multibinder_neverCaches() {
    AtomicInteger unscopedCounter = new AtomicInteger();
    Key<Set<Integer>> size2Key = Key.get(new TypeLiteral<Set<Integer>>() {}, Names.named("size2"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder<Integer> size2 =
                    Multibinder.newSetBinder(binder(), Integer.class, Names.named("size2"));
                size2.addBinding().toProvider(unscopedCounter::incrementAndGet);
                size2.addBinding().toProvider(unscopedCounter::incrementAndGet);
              }
            });
    Provider<Set<Integer>> size2Prov = injector.getProvider(size2Key);

    assertThat(size2Prov.get()).isNotEqualTo(size2Prov.get());
  }

  @Test
  public void testCustomScopedMapBinder_doesNotCacheAcrossScopeResets() {
    SimpleMapScope customScope = new SimpleMapScope();
    AtomicInteger customScopedCounter = new AtomicInteger();
    Key<Map<String, Integer>> customScopedMapKey =
        Key.get(new TypeLiteral<Map<String, Integer>>() {}, Names.named("custom"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(binder(), String.class, Integer.class, Names.named("custom"))
                    .addBinding("c")
                    .toProvider(customScopedCounter::incrementAndGet)
                    .in(customScope);
              }
            });
    Provider<Map<String, Integer>> customMapProv = injector.getProvider(customScopedMapKey);

    int firstCustom = customMapProv.get().get("c");
    assertThat(customMapProv.get().get("c")).isEqualTo(firstCustom);
    customScope.values.clear();
    int secondCustom = customMapProv.get().get("c");

    assertThat(secondCustom).isNotEqualTo(firstCustom);
  }

  @Test
  public void testListenedMapBinder_invokesProvisionListenerEveryTime() {
    AtomicInteger listenerCalls = new AtomicInteger();
    Key<Map<String, String>> listenedMapKey =
        Key.get(new TypeLiteral<Map<String, String>>() {}, Names.named("listened"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(
                        binder(), String.class, String.class, Names.named("listened"))
                    .addBinding("k")
                    .toInstance("v");
                bindListener(
                    binding -> binding.getKey().equals(listenedMapKey),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        listenerCalls.incrementAndGet();
                        provision.provision();
                      }
                    });
              }
            });
    Provider<Map<String, String>> listenedMapProv = injector.getProvider(listenedMapKey);

    assertThat(listenedMapProv.get()).containsExactly("k", "v");
    assertThat(listenedMapProv.get()).containsExactly("k", "v");
    assertThat(listenerCalls.get()).isEqualTo(2);
  }

  @Test
  public void testListenedMultibinder_invokesProvisionListenerEveryTime() {
    AtomicInteger listenerCalls = new AtomicInteger();
    Key<Set<String>> listenedSetKey =
        Key.get(new TypeLiteral<Set<String>>() {}, Names.named("listened"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), String.class, Names.named("listened"))
                    .addBinding()
                    .toInstance("e");
                bindListener(
                    binding -> binding.getKey().equals(listenedSetKey),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        listenerCalls.incrementAndGet();
                        provision.provision();
                      }
                    });
              }
            });
    Provider<Set<String>> listenedSetProv = injector.getProvider(listenedSetKey);

    assertThat(listenedSetProv.get()).containsExactly("e");
    assertThat(listenedSetProv.get()).containsExactly("e");
    assertThat(listenerCalls.get()).isEqualTo(2);
  }

  @Test
  public void testListenedOptionalBinder_invokesProvisionListenerEveryTime() {
    AtomicInteger listenerCalls = new AtomicInteger();
    Key<java.util.Optional<String>> listenedOptKey =
        Key.get(new TypeLiteral<java.util.Optional<String>>() {}, Names.named("listened-opt"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("listened-opt")))
                    .setBinding()
                    .toInstance("opt-v");
                bindListener(
                    binding -> binding.getKey().equals(listenedOptKey),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        listenerCalls.incrementAndGet();
                        provision.provision();
                      }
                    });
              }
            });
    Provider<java.util.Optional<String>> listenedOptProv = injector.getProvider(listenedOptKey);

    assertThat(listenedOptProv.get()).hasValue("opt-v");
    assertThat(listenedOptProv.get()).hasValue("opt-v");
    assertThat(listenerCalls.get()).isEqualTo(2);
  }

  interface CyclicEntry {
    String tag();
  }

  @Singleton
  static final class CyclicEntryImpl implements CyclicEntry {
    final Map<String, CyclicEntry> seenMap;

    @Inject
    CyclicEntryImpl(Map<String, CyclicEntry> seenMap) {
      this.seenMap = seenMap;
    }

    @Override
    public String tag() {
      return "real";
    }
  }

  @Test
  public void testInvariantMapBinder_circularProxyDuringInit_neverCached() {
    Key<Map<String, CyclicEntry>> cyclicMapKey =
        Key.get(new TypeLiteral<Map<String, CyclicEntry>>() {});
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(binder(), String.class, CyclicEntry.class)
                    .addBinding("self")
                    .to(CyclicEntryImpl.class);
              }
            });

    CyclicEntryImpl impl = injector.getInstance(CyclicEntryImpl.class);
    Provider<Map<String, CyclicEntry>> cyclicMapProv = injector.getProvider(cyclicMapKey);
    Map<String, CyclicEntry> afterInit1 = cyclicMapProv.get();
    Map<String, CyclicEntry> afterInit2 = cyclicMapProv.get();

    assertThat(Scopes.isCircularProxy(impl.seenMap.get("self"))).isTrue();
    assertThat(Scopes.isCircularProxy(afterInit1.get("self"))).isFalse();
    assertThat(afterInit1.get("self")).isSameInstanceAs(impl);
    assertThat(afterInit1).isEqualTo(afterInit2);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(afterInit1).isSameInstanceAs(afterInit2);
    }
  }

  @Test
  public void testInvariantMapBinder_transientFailure_recoversAndCachesOnSuccess() {
    AtomicBoolean failFirst = new AtomicBoolean(true);
    Key<Map<String, String>> flakyMapKey =
        Key.get(new TypeLiteral<Map<String, String>>() {}, Names.named("flaky"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(binder(), String.class, String.class, Names.named("flaky"))
                    .addBinding("k")
                    .toProvider(() -> {
                      if (failFirst.compareAndSet(true, false)) {
                        throw new IllegalStateException("transient-failure");
                      }
                      return "recovered";
                    })
                    .in(Scopes.SINGLETON);
              }
            });
    Provider<Map<String, String>> flakyProv = injector.getProvider(flakyMapKey);

    assertThrows(ProvisionException.class, flakyProv::get);
    Map<String, String> recovered1 = flakyProv.get();
    Map<String, String> recovered2 = flakyProv.get();

    assertThat(recovered1).containsExactly("k", "recovered");
    assertThat(recovered1).isEqualTo(recovered2);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(recovered1).isSameInstanceAs(recovered2);
    }
  }

  @Test
  public void testInvariantMapBinder_singleton_sharesMapWithWildcardAndHolder() {
    Injector injector = createCleanSingletonCollectionsInjector();
    Key<Map<String, InvariantService>> cleanMapKey =
        Key.get(new TypeLiteral<Map<String, InvariantService>>() {});
    Key<Map<String, ? extends InvariantService>> cleanExtMapKey =
        Key.get(new TypeLiteral<Map<String, ? extends InvariantService>>() {});

    UnscopedOptionalHolder h1 = injector.getInstance(UnscopedOptionalHolder.class);
    UnscopedOptionalHolder h2 = injector.getInstance(UnscopedOptionalHolder.class);
    Map<String, InvariantService> direct = injector.getProvider(cleanMapKey).get();
    Map<String, ? extends InvariantService> wildcard = injector.getProvider(cleanExtMapKey).get();

    assertThat(h1.map).isEqualTo(h2.map);
    assertThat(direct).isEqualTo(h1.map);
    assertThat(wildcard).isEqualTo(h1.map);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(h1.map).isSameInstanceAs(h2.map);
      assertThat(direct).isSameInstanceAs(h1.map);
      assertThat(wildcard).isSameInstanceAs(h1.map);
    }
  }

  @Test
  public void testInvariantMultibinder_singleton_cachesSetInHolder() {
    Injector injector = createCleanSingletonCollectionsInjector();

    UnscopedOptionalHolder h1 = injector.getInstance(UnscopedOptionalHolder.class);
    UnscopedOptionalHolder h2 = injector.getInstance(UnscopedOptionalHolder.class);

    assertThat(h1.set).isEqualTo(h2.set);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(h1.set).isSameInstanceAs(h2.set);
    }
  }

  @Test
  public void testInvariantOptionalBinder_javaAndGuavaOptionals_cacheSameInstances() {
    Injector injector = createCleanSingletonCollectionsInjector();

    UnscopedOptionalHolder h1 = injector.getInstance(UnscopedOptionalHolder.class);
    UnscopedOptionalHolder h2 = injector.getInstance(UnscopedOptionalHolder.class);

    assertThat(h1.javaOpt).isEqualTo(h2.javaOpt);
    assertThat(h1.guavaOpt).isEqualTo(h2.guavaOpt);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(h1.javaOpt).isSameInstanceAs(h2.javaOpt);
      assertThat(h1.guavaOpt).isSameInstanceAs(h2.guavaOpt);
    }
  }

  interface NestedCyclicEntry {
    String id();
  }

  @Singleton
  static final class NestedCyclicEntryImpl implements NestedCyclicEntry {
    final Map<String, Set<NestedCyclicEntry>> seenNested;

    @Inject
    NestedCyclicEntryImpl(Map<String, Set<NestedCyclicEntry>> seenNested) {
      this.seenNested = seenNested;
    }

    @Override
    public String id() {
      return "real-nested";
    }
  }

  @Test
  public void testNestedInvariantMapBinder_innerSetCircularProxy_neverCachesInnerProxy() {
    Key<Map<String, Set<NestedCyclicEntry>>> nestedMapKey =
        Key.get(new TypeLiteral<Map<String, Set<NestedCyclicEntry>>>() {});
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), NestedCyclicEntry.class)
                    .addBinding()
                    .to(NestedCyclicEntryImpl.class);
                MapBinder.newMapBinder(
                        binder(),
                        new TypeLiteral<String>() {},
                        new TypeLiteral<Set<NestedCyclicEntry>>() {})
                    .addBinding("nested")
                    .to(Key.get(new TypeLiteral<Set<NestedCyclicEntry>>() {}));
              }
            });

    NestedCyclicEntryImpl impl = injector.getInstance(NestedCyclicEntryImpl.class);
    NestedCyclicEntry seenDuringInit = impl.seenNested.get("nested").iterator().next();
    Provider<Map<String, Set<NestedCyclicEntry>>> nestedProv = injector.getProvider(nestedMapKey);
    Map<String, Set<NestedCyclicEntry>> resolved1 = nestedProv.get();
    Map<String, Set<NestedCyclicEntry>> resolved2 = nestedProv.get();
    NestedCyclicEntry afterInit = resolved1.get("nested").iterator().next();

    assertThat(Scopes.isCircularProxy(seenDuringInit)).isTrue();
    assertThat(Scopes.isCircularProxy(afterInit)).isFalse();
    assertThat(afterInit).isSameInstanceAs(impl);
    assertThat(resolved1).isEqualTo(resolved2);
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(resolved1).isSameInstanceAs(resolved2);
    }
  }

  @Test
  public void testSize2Multibinder_duplicateElementsWithoutPermitDuplicates_throwsException() {
    Key<Set<String>> dupSize2Key = Key.get(new TypeLiteral<Set<String>>() {}, Names.named("dup2"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder<String> dup2 =
                    Multibinder.newSetBinder(binder(), String.class, Names.named("dup2"));
                dup2.addBinding().toProvider(() -> "same");
                dup2.addBinding().toProvider(() -> "same");
              }
            });

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(dupSize2Key));

    assertThat(thrown).hasMessageThat().contains("Duplicate elements found in Multibinder Set");
  }

  @Test
  public void testSize2Multibinder_duplicateElementsWithPermitDuplicates_deduplicatesAndCaches() {
    Key<Set<String>> allowDupSize2Key =
        Key.get(new TypeLiteral<Set<String>>() {}, Names.named("allowDup2"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder<String> allowDup2 =
                    Multibinder.newSetBinder(binder(), String.class, Names.named("allowDup2"));
                allowDup2.permitDuplicates();
                allowDup2.addBinding().toInstance("same");
                allowDup2.addBinding().toInstance("same");
              }
            });

    Set<String> deduped1 = injector.getInstance(allowDupSize2Key);
    Set<String> deduped2 = injector.getInstance(allowDupSize2Key);

    assertThat(deduped1).containsExactly("same");
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(deduped1).isSameInstanceAs(deduped2);
    }
  }

  @Test
  public void testSize1Multibinder_nullElement_throwsNullElementDiagnostic() {
    Key<Set<String>> nullSize1SetKey =
        Key.get(new TypeLiteral<Set<String>>() {}, Names.named("nullSet1"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder.newSetBinder(binder(), String.class, Names.named("nullSet1"))
                    .addBinding()
                    .toProvider(() -> null);
              }
            });

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(nullSize1SetKey));

    assertThat(thrown)
        .hasMessageThat()
        .contains("Set injection failed due to null element bound at:");
  }

  @Test
  public void testSize2Multibinder_nullElement_throwsNullElementDiagnostic() {
    Key<Set<String>> nullSize2SetKey =
        Key.get(new TypeLiteral<Set<String>>() {}, Names.named("nullSet2"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                Multibinder<String> nullSet2 =
                    Multibinder.newSetBinder(binder(), String.class, Names.named("nullSet2"));
                nullSet2.addBinding().toInstance("non-null");
                nullSet2.addBinding().toProvider(() -> null);
              }
            });

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(nullSize2SetKey));

    assertThat(thrown)
        .hasMessageThat()
        .contains("Set injection failed due to null element bound at:");
  }

  @Test
  public void testSize1MapBinder_nullValue_throwsNullValueDiagnostic() {
    Key<Map<String, String>> nullSize1MapKey =
        Key.get(new TypeLiteral<Map<String, String>>() {}, Names.named("nullMap1"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder.newMapBinder(
                        binder(), String.class, String.class, Names.named("nullMap1"))
                    .addBinding("k")
                    .toProvider(() -> null);
              }
            });

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(nullSize1MapKey));

    assertThat(thrown)
        .hasMessageThat()
        .contains("Map injection failed due to null value for key \"k\"");
  }

  @Test
  public void testSize1MultimapBinder_nullValue_throwsNullValueDiagnostic() {
    Key<Map<String, Set<String>>> nullSize1MultimapKey =
        Key.get(new TypeLiteral<Map<String, Set<String>>>() {}, Names.named("nullMultimap1"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder<String, String> nullMultimap1 =
                    MapBinder.newMapBinder(
                        binder(), String.class, String.class, Names.named("nullMultimap1"));
                nullMultimap1.permitDuplicates();
                nullMultimap1.addBinding("k").toProvider(() -> null);
              }
            });

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(nullSize1MultimapKey));

    assertThat(thrown)
        .hasMessageThat()
        .contains("Map injection failed due to null value for key \"k\"");
  }

  static final class UnscopedCountingProvider implements Provider<String> {
    static final AtomicInteger instances = new AtomicInteger();

    @Inject
    UnscopedCountingProvider() {
      instances.incrementAndGet();
    }

    @Override
    public String get() {
      return "unscoped-" + instances.get();
    }
  }

  @Test
  public void testInvariantOptional_javaOptionalNullableSingleton_returnsEmptyRepeatedly() {
    Key<java.util.Optional<String>> javaNullKey =
        Key.get(new TypeLiteral<java.util.Optional<String>>() {}, Names.named("null-sing"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("null-sing")))
                    .setBinding()
                    .toProvider(() -> null)
                    .in(Scopes.SINGLETON);
              }
            });

    java.util.Optional<String> j1 = injector.getInstance(javaNullKey);
    java.util.Optional<String> j2 = injector.getInstance(javaNullKey);

    assertThat(j1).isEmpty();
    assertThat(j2).isEmpty();
  }

  @Test
  public void testInvariantOptional_guavaOptionalNullableSingleton_returnsAbsentRepeatedly() {
    Key<com.google.common.base.Optional<String>> guavaNullKey =
        Key.get(
            new TypeLiteral<com.google.common.base.Optional<String>>() {},
            Names.named("null-sing"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(
                        binder(), Key.get(String.class, Names.named("null-sing")))
                    .setBinding()
                    .toProvider(() -> null)
                    .in(Scopes.SINGLETON);
              }
            });

    com.google.common.base.Optional<String> g1 = injector.getInstance(guavaNullKey);
    com.google.common.base.Optional<String> g2 = injector.getInstance(guavaNullKey);

    assertThat(g1.isPresent()).isFalse();
    assertThat(g2.isPresent()).isFalse();
  }

  @Test
  public void testUnscopedBoundProvider_neverCachesProviderInstance() {
    UnscopedCountingProvider.instances.set(0);
    Key<String> unscopedBoundProvKey = Key.get(String.class, Names.named("unscoped-bound-prov"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            binder -> binder.bind(unscopedBoundProvKey).toProvider(UnscopedCountingProvider.class));

    String first = injector.getInstance(unscopedBoundProvKey);
    String second = injector.getInstance(unscopedBoundProvKey);

    assertThat(first).isEqualTo("unscoped-1");
    assertThat(second).isEqualTo("unscoped-2");
    assertThat(UnscopedCountingProvider.instances.get()).isEqualTo(2);
  }

  @Test
  public void testUninitializedBinderFactories_fromElements_neverReportInvariantOrCached() {
    int checkedUninitialized = 0;

    for (Element element : Elements.getElements(newToolStageBinderModule())) {
      if (element instanceof ProviderInstanceBinding) {
        Object userProvider = ((ProviderInstanceBinding<?>) element).getUserSuppliedProvider();
        if (userProvider instanceof InternalProviderInstanceBindingImpl.Factory) {
          InternalFactory<?> factory = (InternalFactory<?>) userProvider;
          assertThat(factory.isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)).isFalse();
          assertThat(factory.peekCachedInvariantValue()).isNull();
          checkedUninitialized++;
        }
      }
    }

    assertThat(checkedUninitialized).isAtLeast(4);
  }

  @Test
  public void testStageToolMapBinderFactory_reportsInvariantWithNullPeek() {
    Injector toolInjector = Guice.createInjector(Stage.TOOL, newToolStageBinderModule());
    InternalFactory<?> toolMapFactory =
        ((BindingImpl<?>)
                toolInjector.getBinding(Key.get(new TypeLiteral<Map<String, String>>() {})))
            .getInternalFactory();

    assertThat(toolMapFactory.isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)).isTrue();
    assertThat(toolMapFactory.peekCachedInvariantValue()).isNull();
  }

  @Test
  public void testStageToolMultimapBinderFactory_reportsInvariantWithNullPeek() {
    Injector toolInjector = Guice.createInjector(Stage.TOOL, newToolStageBinderModule());
    InternalFactory<?> toolMultimapFactory =
        ((BindingImpl<?>)
                toolInjector.getBinding(Key.get(new TypeLiteral<Map<String, Set<String>>>() {})))
            .getInternalFactory();

    assertThat(toolMultimapFactory.isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)).isTrue();
    assertThat(toolMultimapFactory.peekCachedInvariantValue()).isNull();
  }

  @Test
  public void testStageToolMultibinderFactory_reportsInvariantWithNullPeek() {
    Injector toolInjector = Guice.createInjector(Stage.TOOL, newToolStageBinderModule());
    InternalFactory<?> toolSetFactory =
        ((BindingImpl<?>) toolInjector.getBinding(Key.get(new TypeLiteral<Set<String>>() {})))
            .getInternalFactory();

    assertThat(toolSetFactory.isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)).isTrue();
    assertThat(toolSetFactory.peekCachedInvariantValue()).isNull();
  }

  @Test
  public void testStageToolOptionalBinderFactory_reportsInvariantWithNullPeek() {
    Injector toolInjector = Guice.createInjector(Stage.TOOL, newToolStageBinderModule());
    InternalFactory<?> toolJavaOptFactory =
        ((BindingImpl<?>)
                toolInjector.getBinding(Key.get(new TypeLiteral<java.util.Optional<String>>() {})))
            .getInternalFactory();

    assertThat(toolJavaOptFactory.isInvariant(InternalFactory.MAX_INVARIANT_DEPTH)).isTrue();
    assertThat(toolJavaOptFactory.peekCachedInvariantValue()).isNull();
  }

  @Test
  public void testConcurrent_invariantMapBinder_publishesSafely() throws Exception {
    Key<Map<String, InvariantService>> mapKey =
        Key.get(new TypeLiteral<Map<String, InvariantService>>() {});
    Injector injector = createCleanSingletonCollectionsInjector();
    Provider<Map<String, InvariantService>> mapProv = injector.getProvider(mapKey);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            Map<String, InvariantService> m = mapProv.get();
            assertThat(m).hasSize(2);
            assertThat(m.get("a")).isInstanceOf(SingletonServiceA.class);
            assertThat(m.get("b")).isInstanceOf(SingletonServiceB.class);
          }
          return null;
        });

    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(mapProv.get()).isSameInstanceAs(mapProv.get());
    }
  }

  @Test
  public void testConcurrent_invariantMultimapBinder_publishesSafely() throws Exception {
    Key<Map<String, Set<InvariantService>>> multimapKey =
        Key.get(new TypeLiteral<Map<String, Set<InvariantService>>>() {}, Names.named("mm"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                MapBinder<String, InvariantService> mmb =
                    MapBinder.newMapBinder(
                        binder(), String.class, InvariantService.class, Names.named("mm"));
                mmb.permitDuplicates();
                mmb.addBinding("a").to(SingletonServiceA.class);
                mmb.addBinding("a").to(SingletonServiceB.class);
                mmb.addBinding("b").to(SingletonServiceB.class);
              }
            });
    Provider<Map<String, Set<InvariantService>>> mmProv = injector.getProvider(multimapKey);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            Map<String, Set<InvariantService>> mm = mmProv.get();
            assertThat(mm.get("a")).hasSize(2);
            assertThat(mm.get("b")).hasSize(1);
          }
          return null;
        });

    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(mmProv.get()).isSameInstanceAs(mmProv.get());
    }
  }

  @Test
  public void testConcurrent_invariantMultibinder_publishesSafely() throws Exception {
    Key<Set<InvariantService>> setKey = Key.get(new TypeLiteral<Set<InvariantService>>() {});
    Injector injector = createInvariantSingletonCollectionsInjector();
    Provider<Set<InvariantService>> setProv = injector.getProvider(setKey);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            assertThat(setProv.get()).hasSize(2);
          }
          return null;
        });

    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(setProv.get()).isSameInstanceAs(setProv.get());
    }
  }

  @Test
  public void testConcurrent_invariantJavaOptionalBinder_publishesSafely() throws Exception {
    Key<java.util.Optional<InvariantService>> javaOptKey =
        Key.get(new TypeLiteral<java.util.Optional<InvariantService>>() {});
    Injector injector = createCleanSingletonCollectionsInjector();
    SingletonServiceA expectedA = injector.getInstance(SingletonServiceA.class);
    Provider<java.util.Optional<InvariantService>> javaOptProv = injector.getProvider(javaOptKey);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            java.util.Optional<InvariantService> jo = javaOptProv.get();
            assertThat(jo).isPresent();
            assertThat(jo.get()).isSameInstanceAs(expectedA);
          }
          return null;
        });
  }

  @Test
  public void testConcurrent_invariantGuavaOptionalBinder_publishesSafely() throws Exception {
    Key<com.google.common.base.Optional<InvariantService>> guavaOptKey =
        Key.get(new TypeLiteral<com.google.common.base.Optional<InvariantService>>() {});
    Injector injector = createCleanSingletonCollectionsInjector();
    SingletonServiceA expectedA = injector.getInstance(SingletonServiceA.class);
    Provider<com.google.common.base.Optional<InvariantService>> guavaOptProv =
        injector.getProvider(guavaOptKey);

    runConcurrently(
        8,
        () -> {
          for (int j = 0; j < 200; j++) {
            com.google.common.base.Optional<InvariantService> go = guavaOptProv.get();
            assertThat(go.isPresent()).isTrue();
            assertThat(go.get()).isSameInstanceAs(expectedA);
          }
          return null;
        });
  }

  @ProvidedBy(SingletonProvidedByTargetProvider.class)
  interface SingletonProvidedByTarget {
    int id();
  }

  @Singleton
  static final class SingletonProvidedByTargetProvider
      implements Provider<SingletonProvidedByTarget> {
    static final AtomicInteger constructionCount = new AtomicInteger();
    private final AtomicInteger getCount = new AtomicInteger();

    @Inject
    SingletonProvidedByTargetProvider() {
      constructionCount.incrementAndGet();
    }

    @Override
    public SingletonProvidedByTarget get() {
      int id = getCount.incrementAndGet();
      return () -> id;
    }
  }

  @Test
  public void testProvidedBySingletonProvider_reusesCachedProviderAndInvokesGetEachTime() {
    SingletonProvidedByTargetProvider.constructionCount.set(0);
    Injector injector = Guice.createInjector(Stage.DEVELOPMENT);

    SingletonProvidedByTarget first = injector.getInstance(SingletonProvidedByTarget.class);
    SingletonProvidedByTarget second = injector.getInstance(SingletonProvidedByTarget.class);

    assertThat(SingletonProvidedByTargetProvider.constructionCount.get()).isEqualTo(1);
    assertThat(first.id()).isEqualTo(1);
    assertThat(second.id()).isEqualTo(2);
  }

  @Test
  public void testInvariantMapBinder_withInitializedProviderLookupElement_cachesMap() {
    Key<String> targetKey = Key.get(String.class, Names.named("lookupTarget"));
    Key<Map<String, String>> mapKey =
        Key.get(new TypeLiteral<Map<String, String>>() {}, Names.named("lookupMap"));
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(targetKey).toInstance("constant-via-lookup");
                Provider<String> lookup = binder().getProvider(targetKey);
                MapBinder.newMapBinder(
                        binder(), String.class, String.class, Names.named("lookupMap"))
                    .addBinding("k")
                    .toProvider(lookup);
              }
            });
    Provider<Map<String, String>> mapProv = injector.getProvider(mapKey);

    Map<String, String> first = mapProv.get();
    Map<String, String> second = mapProv.get();

    assertThat(first).containsExactly("k", "constant-via-lookup");
    if (!InternalFlags.getUseMethodHandlesOption()) {
      assertThat(second).isSameInstanceAs(first);
    }
  }

  @Test
  public void testModulesOverride_singletonElementOverriddenWithUnscoped_doesNotCacheMap() {
    Key<Integer> valueKey = Key.get(Integer.class, Names.named("overrideVal"));
    Key<Map<String, Integer>> mapKey =
        Key.get(new TypeLiteral<Map<String, Integer>>() {}, Names.named("overrideMap"));
    AtomicInteger counter = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            Modules.override(
                    new AbstractModule() {
                      @Override
                      protected void configure() {
                        bind(valueKey).toInstance(100);
                        MapBinder.newMapBinder(
                                binder(), String.class, Integer.class, Names.named("overrideMap"))
                            .addBinding("k")
                            .to(valueKey);
                      }
                    })
                .with(
                    new AbstractModule() {
                      @Override
                      protected void configure() {
                        bind(valueKey).toProvider(counter::incrementAndGet);
                      }
                    }));
    Provider<Map<String, Integer>> mapProv = injector.getProvider(mapKey);

    assertThat(mapProv.get()).containsExactly("k", 1);
    assertThat(mapProv.get()).containsExactly("k", 2);
  }

  @BindingAnnotation
  @Retention(RetentionPolicy.RUNTIME)
  private @interface FieldTestValue {}

  static final class StaticInjectionTarget {
    @Inject @FieldTestValue static String staticText;

    private StaticInjectionTarget() {}
  }

  static final class StaticWarmupBypassTarget {
    @Inject @FieldTestValue static String staticText;

    private StaticWarmupBypassTarget() {}
  }

  static final class SingleFieldTarget {
    @Inject @FieldTestValue String text;
    @Inject @FieldTestValue private String privateText;
    @Inject @FieldTestValue int count;
    @Inject @FieldTestValue boolean enabled;
    @Inject @FieldTestValue volatile String volatileText;

    @SuppressWarnings({
      "BadInject",
      "UnnecessaryAssignment"
    }) // Exercises legacy @Inject final fallback.
    @Inject
    @FieldTestValue
    final String finalText = String.valueOf("init");

    @Inject
    @Named("listened-field-dep")
    String listenedText;
  }

  @SuppressWarnings(
      "NullablePrimitive") // Intentionally annotates primitive field to test null injection
  // failure.
  static final class NullablePrimitiveTarget {
    @Inject @FieldTestValue @Nullable int nullableCount;
  }

  static final class WideningLongTarget {
    @Inject @FieldTestValue long wideValue;
  }

  static final class SingleMemberOnlyTarget {
    @Inject @FieldTestValue String single;
  }

  static final class MultiMemberTarget {
    @Inject @FieldTestValue String a;
    @Inject @FieldTestValue int b;
    String wired;

    @Inject
    void wire(@FieldTestValue String c) {
      this.wired = c + "-wired";
    }
  }

  static final class OptionalMemberTarget {
    @Inject(optional = true)
    @Named("unbound-optional-field")
    String missingOptional;

    @Inject @FieldTestValue String present;
  }

  static final class ToolableMemberTarget {
    @Inject @FieldTestValue String nonToolableField;
    String toolableResult;

    @Inject
    @Toolable
    void toolableMethod(@FieldTestValue String value) {
      this.toolableResult = value + "-toolable";
    }
  }

  static final class ConcurrentFieldTarget {
    @Inject @FieldTestValue String constantText;
    @Inject @FieldTestValue int count;

    @Inject
    @Named("conc-volatile")
    volatile String volatileText;

    @SuppressWarnings({
      "BadInject",
      "UnnecessaryAssignment"
    }) // Exercises legacy @Inject final fallback.
    @Inject
    @Named("conc-final")
    final String finalText = String.valueOf("init");

    @Inject LookedUpIface linkedSingleton;

    @Inject
    @Named("unscoped-seq")
    Integer unscopedSeq;
  }

  private static Injector createFieldInjectionTestInjector(
      AtomicInteger listenerHits, Key<String> listenedKey, Key<String> unlistenedLookupKey) {
    return Guice.createInjector(
        Stage.PRODUCTION,
        new AbstractModule() {
          @Override
          protected void configure() {
            Key<String> fieldTestStringKey = Key.get(String.class, FieldTestValue.class);
            bind(fieldTestStringKey).toInstance("ok");
            bind(Integer.class).annotatedWith(FieldTestValue.class).toInstance(42);
            bind(Boolean.class).annotatedWith(FieldTestValue.class).toInstance(true);
            bind(LookedUpIface.class).to(LookedUpImpl.class);
            // Both keys use toProvider(getProvider(...)) (otherwise peekable); only listenedKey has
            // a ProvisionListener attached so we verify the listener disables peekInvariantValue
            // and
            // still fires on every post-warmup field injection.
            Key<String> listenedBaseKey = Key.get(String.class, Names.named("listened-base-dep"));
            bind(listenedBaseKey).toInstance("listened-ok");
            bind(unlistenedLookupKey).toProvider(getProvider(fieldTestStringKey));
            bind(listenedKey).toProvider(getProvider(listenedBaseKey));
            bindListener(
                binding -> binding.getKey().equals(listenedKey),
                new ProvisionListener() {
                  @Override
                  public <T> void onProvision(ProvisionInvocation<T> provision) {
                    listenerHits.incrementAndGet();
                    provision.provision();
                  }
                });
            requestStaticInjection(StaticInjectionTarget.class);
          }
        });
  }

  private static InjectionPoint findFieldInjectionPoint(Class<?> type, String fieldName) {
    for (InjectionPoint ip : InjectionPoint.forInstanceMethodsAndFields(type)) {
      if (fieldName.equals(ip.getMember().getName())) {
        return ip;
      }
    }
    throw new AssertionError("Field injection point not found: " + fieldName);
  }

  private static void warmUpFieldInjector(
      SingleFieldInjector fieldInjector, InternalContext ctx, Object target, int count)
      throws InternalProvisionException {
    for (int i = 0; i < count; i++) {
      fieldInjector.inject(ctx, target);
    }
  }

  @CanIgnoreReturnValue
  private static SingleFieldTarget injectMembersRepeatedly(
      MembersInjector<SingleFieldTarget> mi, int count) {
    SingleFieldTarget last = null;
    for (int i = 0; i < count; i++) {
      SingleFieldTarget target = new SingleFieldTarget();
      mi.injectMembers(target);
      last = target;
    }
    return last;
  }

  @Test
  @SuppressWarnings("UnnecessaryAssignment") // Resets static @Inject field between test runs.
  public void testStaticFieldInjection_requestsStaticInjection_setsStaticField() {
    StaticInjectionTarget.staticText = null;
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));

    Injector unused =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);

    assertThat(StaticInjectionTarget.staticText).isEqualTo("ok");
  }

  @Test
  public void testPeekInvariantValue_constantBinding_returnsConstant() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    InternalFactory<?> constFactory =
        ((BindingImpl<?>) injector.getBinding(Key.get(String.class, FieldTestValue.class)))
            .getInternalFactory();

    assertThat(InternalFactory.peekInvariantValue(constFactory)).isEqualTo("ok");
  }

  @Test
  public void testPeekInvariantValue_linkedSingleton_returnsSingletonInstance() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    InternalFactory<?> linkedSingFactory =
        ((BindingImpl<?>) injector.getBinding(LookedUpIface.class)).getInternalFactory();

    assertThat(InternalFactory.peekInvariantValue(linkedSingFactory))
        .isSameInstanceAs(injector.getInstance(LookedUpImpl.class));
  }

  @Test
  public void testPeekInvariantValue_unlistenedLookupBinding_returnsConstant() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    InternalFactory<?> unlistenedLookupFactory =
        ((BindingImpl<?>) injector.getBinding(unlistenedLookupKey)).getInternalFactory();

    assertThat(InternalFactory.peekInvariantValue(unlistenedLookupFactory)).isEqualTo("ok");
  }

  @Test
  public void testPeekInvariantValue_listenedLookupBinding_returnsNullToPreserveListener() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    InternalFactory<?> listenedFactory =
        ((BindingImpl<?>) injector.getBinding(listenedKey)).getInternalFactory();

    assertThat(InternalFactory.peekInvariantValue(listenedFactory)).isNull();
  }

  @Test
  public void testMembersInjectorImpl_exposesMemberInjectorsAndInjectionPoints() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);

    MembersInjectorImpl<SingleFieldTarget> impl =
        (MembersInjectorImpl<SingleFieldTarget>)
            injector.getMembersInjector(SingleFieldTarget.class);

    assertThat(impl.getMemberInjectors()).hasSize(7);
    assertThat(impl.getInjectionPoints()).hasSize(7);
  }

  @Test
  public void testSingleFieldInjector_postWarmupMethodHandle_injectsInstanceFields() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    MembersInjector<SingleFieldTarget> mi = injector.getMembersInjector(SingleFieldTarget.class);

    // Warm up through calls #1..#1024 (Field.set), resolution at #1025, and hot MethodHandle calls.
    SingleFieldTarget target = injectMembersRepeatedly(mi, 1030);

    assertThat(target.text).isEqualTo("ok");
    assertThat(target.privateText).isEqualTo("ok");
    assertThat(target.count).isEqualTo(42);
    assertThat(target.enabled).isTrue();
    assertThat(target.volatileText).isEqualTo("ok");
    assertThat(target.finalText).isEqualTo("ok");
    assertThat(target.listenedText).isEqualTo("listened-ok");
  }

  @Test
  public void testSingleFieldInjector_postWarmupMethodHandle_invokesProvisionListenerEveryTime() {
    AtomicInteger listenerHits = new AtomicInteger();
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(listenerHits, listenedKey, unlistenedLookupKey);
    MembersInjector<SingleFieldTarget> mi = injector.getMembersInjector(SingleFieldTarget.class);

    injectMembersRepeatedly(mi, 1030);

    assertThat(listenerHits.get()).isEqualTo(1030);
  }

  @Test
  @SuppressWarnings("UnnecessaryAssignment") // Resets static @Inject field between test runs.
  public void testSingleFieldInjector_staticFieldBypass_injectsAcrossWarmupThreshold()
      throws Exception {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    InjectionPoint staticPoint =
        InjectionPoint.forStaticMethodsAndFields(StaticWarmupBypassTarget.class).iterator().next();
    SingleFieldInjector staticFieldInjector =
        new SingleFieldInjector((InjectorImpl) injector, staticPoint, new Errors());

    Object stateAfterFirstCall;
    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      StaticWarmupBypassTarget.staticText = null;
      staticFieldInjector.inject(ctx, null);
      stateAfterFirstCall = staticFieldInjector.fastState;
      warmUpFieldInjector(staticFieldInjector, ctx, null, 1028);
      StaticWarmupBypassTarget.staticText = null;
      staticFieldInjector.inject(ctx, null);
    }

    assertThat(StaticWarmupBypassTarget.staticText).isEqualTo("ok");
    assertThat(stateAfterFirstCall).isNotNull();
    assertThat(staticFieldInjector.fastState).isSameInstanceAs(stateAfterFirstCall);
    assertThat(staticFieldInjector.fastState).isNotInstanceOf(MethodHandle.class);
  }

  @Test
  public void testSingleFieldInjector_volatileFieldBypass_staysNonMethodHandleAcrossWarmup()
      throws Exception {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    SingleFieldInjector volatileInjector =
        new SingleFieldInjector(
            (InjectorImpl) injector,
            findFieldInjectionPoint(SingleFieldTarget.class, "volatileText"),
            new Errors());
    SingleFieldTarget target = new SingleFieldTarget();

    Object stateAfterFirstCall;
    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      volatileInjector.inject(ctx, target);
      stateAfterFirstCall = volatileInjector.fastState;
      warmUpFieldInjector(volatileInjector, ctx, target, 1029);
    }

    assertThat(target.volatileText).isEqualTo("ok");
    assertThat(stateAfterFirstCall).isNotNull();
    assertThat(volatileInjector.fastState).isSameInstanceAs(stateAfterFirstCall);
    assertThat(volatileInjector.fastState).isNotInstanceOf(MethodHandle.class);
  }

  @Test
  public void testSingleFieldInjector_finalFieldBypass_staysNonMethodHandleAcrossWarmup()
      throws Exception {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    SingleFieldInjector finalInjector =
        new SingleFieldInjector(
            (InjectorImpl) injector,
            findFieldInjectionPoint(SingleFieldTarget.class, "finalText"),
            new Errors());
    SingleFieldTarget target = new SingleFieldTarget();

    Object stateAfterFirstCall;
    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      finalInjector.inject(ctx, target);
      stateAfterFirstCall = finalInjector.fastState;
      warmUpFieldInjector(finalInjector, ctx, target, 1029);
    }

    assertThat(target.finalText).isEqualTo("ok");
    assertThat(stateAfterFirstCall).isNotNull();
    assertThat(finalInjector.fastState).isSameInstanceAs(stateAfterFirstCall);
    assertThat(finalInjector.fastState).isNotInstanceOf(MethodHandle.class);
  }

  @Test
  public void testMembersInjectorImpl_singleMemberTarget_injectsViaSingleElementFastPath() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    MembersInjector<SingleMemberOnlyTarget> singleMi =
        injector.getMembersInjector(SingleMemberOnlyTarget.class);
    SingleMemberOnlyTarget singleTarget = new SingleMemberOnlyTarget();

    singleMi.injectMembers(singleTarget);

    assertThat(singleTarget.single).isEqualTo("ok");
  }

  @Test
  public void testMembersInjectorImpl_multiMemberTarget_injectsFieldsAndMethods() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    MembersInjector<MultiMemberTarget> multiMi =
        injector.getMembersInjector(MultiMemberTarget.class);
    MultiMemberTarget multiTarget = new MultiMemberTarget();

    multiMi.injectMembers(multiTarget);

    assertThat(multiTarget.a).isEqualTo("ok");
    assertThat(multiTarget.b).isEqualTo(42);
    assertThat(multiTarget.wired).isEqualTo("ok-wired");
  }

  @Test
  public void testMembersInjectorImpl_optionalUnboundField_trimsInjectorArray() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    MembersInjectorImpl<OptionalMemberTarget> optMi =
        (MembersInjectorImpl<OptionalMemberTarget>)
            injector.getMembersInjector(OptionalMemberTarget.class);
    OptionalMemberTarget optTarget = new OptionalMemberTarget();

    optMi.injectMembers(optTarget);

    assertThat(optMi.getMemberInjectors()).hasSize(1);
    assertThat(optTarget.missingOptional).isNull();
    assertThat(optTarget.present).isEqualTo("ok");
  }

  @Test
  public void testMembersInjectorImpl_toolableOnly_invokesOnlyToolableMembers() throws Exception {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    MembersInjectorImpl<ToolableMemberTarget> toolableMi =
        (MembersInjectorImpl<ToolableMemberTarget>)
            injector.getMembersInjector(ToolableMemberTarget.class);
    ToolableMemberTarget toolableTarget = new ToolableMemberTarget();

    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      toolableMi.doInjectMembers(toolableTarget, ctx, /* toolableOnly= */ true);
    }

    assertThat(toolableTarget.nonToolableField).isNull();
    assertThat(toolableTarget.toolableResult).isEqualTo("ok-toolable");
  }

  @Test
  public void testMembersInjectorImpl_emptyTarget_hasEmptyInjectorsAndPoints() {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);

    MembersInjectorImpl<?> emptyMi =
        (MembersInjectorImpl<?>) injector.getMembersInjector(Object.class);

    assertThat(emptyMi.getMemberInjectors()).isEmpty();
    assertThat(emptyMi.getInjectionPoints()).isEmpty();
  }

  @Test
  public void testSingleFieldInjector_postWarmupNullReceiver_throwsNullPointerException()
      throws Exception {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    SingleFieldInjector warmStr =
        new SingleFieldInjector(
            (InjectorImpl) injector,
            findFieldInjectionPoint(SingleFieldTarget.class, "text"),
            new Errors());

    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      warmUpFieldInjector(warmStr, ctx, new SingleFieldTarget(), 1030);
      assertThat(warmStr.fastState).isInstanceOf(MethodHandle.class);
      assertThrows(NullPointerException.class, () -> warmStr.inject(ctx, null));
    }
  }

  @Test
  public void testSingleFieldInjector_postWarmupWrongReceiver_throwsIllegalArgumentException()
      throws Exception {
    Key<String> listenedKey = Key.get(String.class, Names.named("listened-field-dep"));
    Key<String> unlistenedLookupKey = Key.get(String.class, Names.named("unlistened-field-dep"));
    Injector injector =
        createFieldInjectionTestInjector(new AtomicInteger(), listenedKey, unlistenedLookupKey);
    SingleFieldInjector warmStr =
        new SingleFieldInjector(
            (InjectorImpl) injector,
            findFieldInjectionPoint(SingleFieldTarget.class, "text"),
            new Errors());

    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      warmUpFieldInjector(warmStr, ctx, new SingleFieldTarget(), 1030);
      assertThat(warmStr.fastState).isInstanceOf(MethodHandle.class);
      assertThrows(IllegalArgumentException.class, () -> warmStr.inject(ctx, "wrong-receiver"));
    }
  }

  @Test
  @SuppressWarnings("unchecked") // Intentionally returns mismatched runtime type to test fallback.
  public void testSingleFieldInjector_postWarmupIncompatibleValueType_throwsIllegalArgument()
      throws Exception {
    AtomicReference<Object> rawTextValue = new AtomicReference<>("ok");
    Scope dynamicTextScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> (T) rawTextValue.get();
          }
        };
    Injector rawTextInjector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class)
                    .annotatedWith(FieldTestValue.class)
                    .toProvider(() -> "unused")
                    .in(dynamicTextScope);
              }
            });
    SingleFieldInjector rawStrInjector =
        new SingleFieldInjector(
            (InjectorImpl) rawTextInjector,
            findFieldInjectionPoint(SingleFieldTarget.class, "text"),
            new Errors());

    try (InternalContext ctx = ((InjectorImpl) rawTextInjector).enterContext()) {
      SingleFieldTarget t = new SingleFieldTarget();
      warmUpFieldInjector(rawStrInjector, ctx, t, 1030);
      assertThat(rawStrInjector.fastState).isInstanceOf(MethodHandle.class);
      assertThat(t.text).isEqualTo("ok");
      rawTextValue.set(Integer.valueOf(99));
      assertThrows(IllegalArgumentException.class, () -> rawStrInjector.inject(ctx, t));
    }
  }

  @Test
  @SuppressWarnings({"rawtypes", "unchecked"}) // Intentionally binds raw Key to feed null to int.
  public void testSingleFieldInjector_postWarmupNullIntoPrimitive_throwsIllegalArgument()
      throws Exception {
    AtomicReference<Object> rawIntValue = new AtomicReference<>(Integer.valueOf(7));
    Injector badPrimInjector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind((Key) Key.get(Integer.class, FieldTestValue.class))
                    .toProvider(rawIntValue::get);
              }
            });
    SingleFieldInjector intFieldInjector =
        new SingleFieldInjector(
            (InjectorImpl) badPrimInjector,
            findFieldInjectionPoint(NullablePrimitiveTarget.class, "nullableCount"),
            new Errors());

    try (InternalContext badCtx = ((InjectorImpl) badPrimInjector).enterContext()) {
      NullablePrimitiveTarget primTarget = new NullablePrimitiveTarget();
      warmUpFieldInjector(intFieldInjector, badCtx, primTarget, 1030);
      assertThat(intFieldInjector.fastState).isInstanceOf(MethodHandle.class);
      assertThat(primTarget.nullableCount).isEqualTo(7);
      rawIntValue.set(null);
      assertThrows(
          IllegalArgumentException.class, () -> intFieldInjector.inject(badCtx, primTarget));
    }
  }

  @Test
  @SuppressWarnings("unchecked") // Intentionally returns Integer to test widening into long field.
  public void testSingleFieldInjector_postWarmupPrimitiveWidening_convertsIntegerToLong()
      throws Exception {
    AtomicReference<Object> rawLongValue = new AtomicReference<>(Long.valueOf(100L));
    Scope dynamicLongScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            return () -> (T) rawLongValue.get();
          }
        };
    Injector wideningInjector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(Long.class)
                    .annotatedWith(FieldTestValue.class)
                    .toProvider(() -> 0L)
                    .in(dynamicLongScope);
              }
            });
    SingleFieldInjector longFieldInjector =
        new SingleFieldInjector(
            (InjectorImpl) wideningInjector,
            findFieldInjectionPoint(WideningLongTarget.class, "wideValue"),
            new Errors());

    try (InternalContext ctx = ((InjectorImpl) wideningInjector).enterContext()) {
      WideningLongTarget wideTarget = new WideningLongTarget();
      warmUpFieldInjector(longFieldInjector, ctx, wideTarget, 1030);
      assertThat(longFieldInjector.fastState).isInstanceOf(MethodHandle.class);
      assertThat(wideTarget.wideValue).isEqualTo(100L);
      rawLongValue.set(Integer.valueOf(55));
      longFieldInjector.inject(ctx, wideTarget);
      assertThat(wideTarget.wideValue).isEqualTo(55L);
    }
  }

  @Test
  public void testSingleFieldInjector_concurrentWarmupStress() throws Exception {
    AtomicInteger seq = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(FieldTestValue.class).toInstance("conc-ok");
                bind(String.class)
                    .annotatedWith(Names.named("conc-volatile"))
                    .toInstance("conc-vol");
                bind(String.class).annotatedWith(Names.named("conc-final")).toInstance("conc-fin");
                bind(Integer.class).annotatedWith(FieldTestValue.class).toInstance(17);
                bind(LookedUpIface.class).to(LookedUpImpl.class);
                bind(Integer.class)
                    .annotatedWith(Names.named("unscoped-seq"))
                    .toProvider(seq::incrementAndGet);
              }
            });

    MembersInjector<ConcurrentFieldTarget> mi =
        injector.getMembersInjector(ConcurrentFieldTarget.class);
    LookedUpImpl expectedSingleton = injector.getInstance(LookedUpImpl.class);
    int threads = 8;
    int perThread = 300;

    runConcurrently(
        threads,
        () -> {
          int prevSeq = 0;
          for (int j = 0; j < perThread; j++) {
            ConcurrentFieldTarget target = new ConcurrentFieldTarget();
            mi.injectMembers(target);
            assertThat(target.constantText).isEqualTo("conc-ok");
            assertThat(target.count).isEqualTo(17);
            assertThat(target.volatileText).isEqualTo("conc-vol");
            assertThat(target.finalText).isEqualTo("conc-fin");
            assertThat(target.linkedSingleton).isSameInstanceAs(expectedSingleton);
            assertThat(target.unscopedSeq).isGreaterThan(prevSeq);
            prevSeq = target.unscopedSeq;
          }
          return null;
        });

    assertThat(seq.get()).isEqualTo(threads * perThread);
  }

  @Test
  public void testSingleFieldInjector_concurrentWarmup_reachesTerminalMethodHandleState()
      throws Exception {
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(FieldTestValue.class).toInstance("mh-ok");
              }
            });
    SingleFieldInjector fieldInjector =
        new SingleFieldInjector(
            (InjectorImpl) injector,
            findFieldInjectionPoint(SingleMemberOnlyTarget.class, "single"),
            new Errors());

    runConcurrently(
        8,
        () -> {
          try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
            for (int j = 0; j < 1100; j++) {
              SingleMemberOnlyTarget target = new SingleMemberOnlyTarget();
              fieldInjector.inject(ctx, target);
              assertThat(target.single).isEqualTo("mh-ok");
            }
          }
          return null;
        });

    assertThat(fieldInjector.fastState).isInstanceOf(MethodHandle.class);
  }
}
