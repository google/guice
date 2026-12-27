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
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;

import com.google.inject.AbstractModule;
import com.google.inject.Binding;
import com.google.inject.ConfigurationException;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.MembersInjector;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import com.google.inject.TypeLiteral;
import com.google.inject.matcher.Matchers;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.TypeEncounter;
import com.google.inject.spi.TypeListener;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Unit and concurrency tests for {@link InjectorJitBindingData} staged publication and lock-free
 * JIT binding lookup paths in {@link InjectorImpl}.
 */
@RunWith(JUnit4.class)
public final class InjectorJitBindingDataTest {

  private interface MissingDependency {}

  private static final class ParentJit {
    @Inject
    ParentJit() {}
  }

  private static final class RolledBackJit {
    @Inject
    RolledBackJit() {}
  }

  private static final class DirectPublishedJit {
    @Inject
    DirectPublishedJit() {}
  }

  private static final class SlowInitJit {
    final String value;

    @Inject
    SlowInitJit(@Named("msg") String value) {
      this.value = value;
    }
  }

  private static final class SlowFailingJit {
    @Inject
    SlowFailingJit(ParentJit unusedOk) {}
  }

  @Singleton
  private static final class CircularA {
    final Provider<CircularB> b;

    @Inject
    CircularA(Provider<CircularB> b) {
      this.b = b;
    }
  }

  @Singleton
  private static final class CircularB {
    final CircularA a;

    @Inject
    CircularB(CircularA a) {
      this.a = a;
    }
  }

  private static final class BrokenCircularA {
    @Inject
    BrokenCircularA(Provider<BrokenCircularB> unusedB, MissingDependency unusedMissing) {}
  }

  private static final class BrokenCircularB {
    @Inject
    BrokenCircularB(BrokenCircularA unusedA) {}
  }

  private static final class AfterFailureProbe {
    @Inject
    AfterFailureProbe() {}
  }

  private static final class LoadingInner {
    @Inject
    LoadingInner(Provider<LoadingOuter> unusedOuter, MissingDependency unusedMissing) {}
  }

  private static final class LoadingOuter {
    @Inject
    LoadingOuter(LoadingInner unusedInner, AfterFailureProbe unusedProbe) {}
  }

  private static final class ChildOnlyJit {
    final String secret;

    @Inject
    ChildOnlyJit(@Named("childOnly") String secret) {
      this.secret = secret;
    }
  }

  private static final class GrandchildOnlyJit {
    final String secret;

    @Inject
    GrandchildOnlyJit(@Named("grandchildOnly") String secret) {
      this.secret = secret;
    }
  }

  private static final class ParentJitFieldHolder {
    @Inject ParentJit target;
  }

  private static final class ExplicitCtorTarget {
    ExplicitCtorTarget() {}
  }

  private static final class ExplicitCtorHolder {
    @Inject
    @Named("attr")
    ExplicitCtorTarget target;
  }

  @Test
  public void childJitBindingData_sharesRootLock() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(root));

    assertThat(child.lock()).isSameInstanceAs(root.lock());
  }

  @Test
  public void emptyJitBindingData_hasNoBindings() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(root));

    synchronized (child.lock()) {
      assertThat(root.getJitBindings()).isEmpty();
      assertThat(child.getJitBindings()).isEmpty();
    }
    assertThat(root.getPublishedJitBinding(Key.get(ParentJit.class))).isNull();
    assertThat(child.getPublishedJitBinding(Key.get(ChildOnlyJit.class))).isNull();
  }

  @Test
  public void putJitBinding_outsideCreationScope_publishesImmediately() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    Key<DirectPublishedJit> directKey = Key.get(DirectPublishedJit.class);
    BindingImpl<DirectPublishedJit> directBinding = rootJitBinding(directKey);

    synchronized (root.lock()) {
      root.putJitBinding(directKey, directBinding);

      assertThat(root.getPublishedJitBinding(directKey)).isSameInstanceAs(directBinding);
      assertThat(root.getJitBindings()).containsExactly(directKey, directBinding);
    }
  }

  @Test
  public void putJitBinding_insideCreationScope_isVisibleSynchronizedButNotLockFree() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(root));
    Key<DirectPublishedJit> directKey = Key.get(DirectPublishedJit.class);
    BindingImpl<DirectPublishedJit> directBinding = rootJitBinding(directKey);
    Key<ParentJit> rootKey = Key.get(ParentJit.class);
    BindingImpl<ParentJit> rootBinding = rootJitBinding(rootKey);

    synchronized (child.lock()) {
      root.putJitBinding(directKey, directBinding);
      child.beginJitCreation();
      root.putJitBinding(rootKey, rootBinding);

      assertThat(root.getJitBinding(rootKey)).isSameInstanceAs(rootBinding);
      assertThat(root.getJitBindings())
          .containsExactly(directKey, directBinding, rootKey, rootBinding);
      assertThat(root.getPublishedJitBinding(rootKey)).isNull();
    }
  }

  @Test
  public void nestedEndJitCreation_doesNotPublishUntilOutermostExit() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(root));
    Key<ParentJit> rootKey = Key.get(ParentJit.class);
    BindingImpl<ParentJit> rootBinding = rootJitBinding(rootKey);
    Key<ChildOnlyJit> childKey = Key.get(ChildOnlyJit.class);
    BindingImpl<ChildOnlyJit> childBinding = childOnlyJitBinding();

    synchronized (child.lock()) {
      child.beginJitCreation();
      child.beginJitCreation();
      root.putJitBinding(rootKey, rootBinding);
      child.putJitBinding(childKey, childBinding);

      // Inner exit must NOT flush yet.
      child.endJitCreation();
      assertThat(root.getPublishedJitBinding(rootKey)).isNull();
      assertThat(child.getPublishedJitBinding(childKey)).isNull();

      // Outermost exit flushes remaining staged bindings.
      child.endJitCreation();
      assertThat(root.getPublishedJitBinding(rootKey)).isSameInstanceAs(rootBinding);
      assertThat(child.getPublishedJitBinding(childKey)).isSameInstanceAs(childBinding);
    }
  }

  @Test
  public void outermostEndJitCreation_flushesStagedBindingsAcrossRootAndChild() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(root));
    Key<ParentJit> rootKey = Key.get(ParentJit.class);
    BindingImpl<ParentJit> rootBinding = rootJitBinding(rootKey);
    Key<ChildOnlyJit> childKey = Key.get(ChildOnlyJit.class);
    BindingImpl<ChildOnlyJit> childBinding = childOnlyJitBinding();

    synchronized (child.lock()) {
      child.beginJitCreation();
      root.putJitBinding(rootKey, rootBinding);
      child.putJitBinding(childKey, childBinding);
      assertThat(child.getJitBinding(childKey)).isSameInstanceAs(childBinding);
      assertThat(child.getJitBindings()).containsExactly(childKey, childBinding);
      assertThat(child.getPublishedJitBinding(childKey)).isNull();

      child.endJitCreation();

      assertThat(root.getPublishedJitBinding(rootKey)).isSameInstanceAs(rootBinding);
      assertThat(child.getPublishedJitBinding(childKey)).isSameInstanceAs(childBinding);
      assertThat(child.getJitBindings()).containsExactly(childKey, childBinding);
    }
  }

  @Test
  public void endJitCreation_withoutMatchingBegin_throwsAndPreservesDepth() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    Key<ParentJit> rootKey = Key.get(ParentJit.class);
    BindingImpl<ParentJit> rootBinding = rootJitBinding(rootKey);

    synchronized (root.lock()) {
      assertThrows(IllegalStateException.class, root::endJitCreation);

      // Depth must remain 0 so a subsequent beginJitCreation() still stages instead of publishing.
      root.beginJitCreation();
      root.putJitBinding(rootKey, rootBinding);
      assertThat(root.getPublishedJitBinding(rootKey)).isNull();

      root.endJitCreation();
      assertThat(root.getPublishedJitBinding(rootKey)).isSameInstanceAs(rootBinding);
    }
  }

  @Test
  public void endJitCreation_whenFlushThrows_clearsRemainingDirtyStaged() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(root));
    Key<ParentJit> rootKey = Key.get(ParentJit.class);
    Key<ChildOnlyJit> childKey = Key.get(ChildOnlyJit.class);
    BindingImpl<ChildOnlyJit> childBinding = childOnlyJitBinding();

    synchronized (child.lock()) {
      child.beginJitCreation();
      // Null value in HashMap-backed staging triggers NullPointerException in
      // ConcurrentHashMap.putAll when flushing root before child.
      root.putJitBinding(rootKey, null);
      child.putJitBinding(childKey, childBinding);

      assertThrows(NullPointerException.class, child::endJitCreation);

      assertThat(child.getJitBindings()).isEmpty();
      // Subsequent JIT creation on child must still register in dirtyStaged and flush cleanly.
      child.beginJitCreation();
      child.putJitBinding(childKey, childBinding);
      assertThat(child.getPublishedJitBinding(childKey)).isNull();

      child.endJitCreation();
      assertThat(child.getPublishedJitBinding(childKey)).isSameInstanceAs(childBinding);
    }
  }

  @Test
  public void removeJitBinding_whileStaged_preventsPublicationOnExit() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    Key<RolledBackJit> rolledBackKey = Key.get(RolledBackJit.class);
    BindingImpl<RolledBackJit> rolledBackBinding = rootJitBinding(rolledBackKey);

    synchronized (root.lock()) {
      root.beginJitCreation();
      root.putJitBinding(rolledBackKey, rolledBackBinding);
      root.removeJitBinding(rolledBackKey);
      root.endJitCreation();

      assertThat(root.getPublishedJitBinding(rolledBackKey)).isNull();
      assertThat(root.getJitBinding(rolledBackKey)).isNull();
      assertThat(root.getJitBindings()).isEmpty();
    }
  }

  @Test
  public void removeJitBinding_whenPublished_clearsPublishedAndSynchronizedViews() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    Key<DirectPublishedJit> directKey = Key.get(DirectPublishedJit.class);
    BindingImpl<DirectPublishedJit> directBinding = rootJitBinding(directKey);
    Key<ParentJit> rootKey = Key.get(ParentJit.class);
    BindingImpl<ParentJit> rootBinding = rootJitBinding(rootKey);

    synchronized (root.lock()) {
      root.putJitBinding(directKey, directBinding);
      root.putJitBinding(rootKey, rootBinding);

      root.removeJitBinding(directKey);

      assertThat(root.getPublishedJitBinding(directKey)).isNull();
      assertThat(root.getJitBinding(directKey)).isNull();
      assertThat(root.getJitBindings()).containsExactly(rootKey, rootBinding);
    }
  }

  @Test
  public void addFailedJitBinding_marksKeyAsFailed() {
    InjectorJitBindingData root = new InjectorJitBindingData(Optional.empty());
    Key<RolledBackJit> rolledBackKey = Key.get(RolledBackJit.class);

    synchronized (root.lock()) {
      assertThat(root.isFailedJitBinding(rolledBackKey)).isFalse();

      root.addFailedJitBinding(rolledBackKey);

      assertThat(root.isFailedJitBinding(rolledBackKey)).isTrue();
    }
  }

  @Test
  public void concurrentReadersNeverObservePartiallyInitializedJitBinding_success()
      throws Exception {
    CountDownLatch inInitialize = new CountDownLatch(1);
    CountDownLatch readerCheckedUnpublished = new CountDownLatch(1);

    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindConstant().annotatedWith(Names.named("msg")).to("hello");
                    bindListener(
                        Matchers.only(TypeLiteral.get(SlowInitJit.class)),
                        new TypeListener() {
                          @Override
                          public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                            inInitialize.countDown();
                            try {
                              assertThat(readerCheckedUnpublished.await(10, SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(e);
                            }
                          }
                        });
                  }
                });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Key<SlowInitJit> key = Key.get(SlowInitJit.class);
      Future<SlowInitJit> creatorFuture = executor.submit(() -> injector.getInstance(key));
      assertThat(inInitialize.await(10, SECONDS)).isTrue();

      // While SlowInitJit is staged inside initializeJitBinding, lock-free lookup must return null.
      assertThat(injector.getJitBindingData().getPublishedJitBinding(key)).isNull();

      // Launch a concurrent reader that will race while the creator unblocks and publishes.
      Future<SlowInitJit> readerFuture =
          executor.submit(() -> {
            assertThat(injector.getJitBindingData().getPublishedJitBinding(key)).isNull();
            readerCheckedUnpublished.countDown();
            return injector.getInstance(key);
          });

      assertThat(creatorFuture.get(10, SECONDS).value).isEqualTo("hello");
      assertThat(readerFuture.get(10, SECONDS).value).isEqualTo("hello");
      assertThat(injector.getJitBindingData().getPublishedJitBinding(key)).isNotNull();
      assertThat(injector.getExistingBinding(key)).isNotNull();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void concurrentReadersNeverObservePartiallyInitializedJitBinding_failureRollback()
      throws Exception {
    CountDownLatch inInitialize = new CountDownLatch(1);
    CountDownLatch readerCheckedUnpublished = new CountDownLatch(1);

    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindListener(
                        Matchers.only(TypeLiteral.get(SlowFailingJit.class)),
                        new TypeListener() {
                          @Override
                          public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                            inInitialize.countDown();
                            try {
                              assertThat(readerCheckedUnpublished.await(10, SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(e);
                            }
                            encounter.addError("intentional JIT init failure");
                          }
                        });
                  }
                });

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Key<SlowFailingJit> key = Key.get(SlowFailingJit.class);
      Future<ConfigurationException> creatorFuture =
          executor.submit(
              () -> assertThrows(ConfigurationException.class, () -> injector.getInstance(key)));
      assertThat(inInitialize.await(10, SECONDS)).isTrue();

      Future<Binding<SlowFailingJit>> readerFuture =
          executor.submit(() -> {
            assertThat(injector.getJitBindingData().getPublishedJitBinding(key)).isNull();
            // Even the valid inner dependency ParentJit stays staged until outermost exit.
            assertThat(
                    injector.getJitBindingData().getPublishedJitBinding(Key.get(ParentJit.class)))
                .isNull();
            readerCheckedUnpublished.countDown();
            return injector.getExistingBinding(key);
          });

      assertThat(creatorFuture.get(10, SECONDS)).isNotNull();
      assertThat(readerFuture.get(10, SECONDS)).isNull();
      assertThat(injector.getJitBindingData().getPublishedJitBinding(key)).isNull();
      // Valid non-rolled-back dependency ParentJit is published once outermost creation exits.
      assertThat(injector.getJitBindingData().getPublishedJitBinding(Key.get(ParentJit.class)))
          .isNotNull();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void concurrentValidCircularJitLookups_publishSingletonsConsistently() throws Exception {
    runConcurrentRounds(
        /* rounds= */ 5,
        /* threads= */ 8,
        () -> {
          Injector injector = Guice.createInjector();
          AtomicReference<CircularA> firstA = new AtomicReference<>();
          return (tid, barrier) ->
              () -> {
                barrier.await(10, SECONDS);
                if (tid % 2 == 0) {
                  CircularA a = injector.getInstance(CircularA.class);
                  firstA.compareAndSet(null, a);
                  assertThat(a).isSameInstanceAs(firstA.get());
                  assertThat(a.b.get().a).isSameInstanceAs(a);
                  assertThat(injector.getExistingBinding(Key.get(CircularA.class))).isNotNull();
                } else {
                  CircularB b = injector.getProvider(CircularB.class).get();
                  firstA.compareAndSet(null, b.a);
                  assertThat(b.a).isSameInstanceAs(firstA.get());
                  assertThat(injector.getBinding(CircularB.class)).isNotNull();
                }
                return null;
              };
        });
  }

  @Test
  public void concurrentFailingCircularJitLookups_rollBackWithoutPublishing() throws Exception {
    runConcurrentRounds(
        /* rounds= */ 5,
        /* threads= */ 8,
        () -> {
          Injector injector = Guice.createInjector();
          return (tid, barrier) ->
              () -> {
                barrier.await(10, SECONDS);
                assertThrows(
                    ConfigurationException.class,
                    () -> injector.getInstance(BrokenCircularA.class));
                assertThat(injector.getExistingBinding(Key.get(BrokenCircularA.class))).isNull();
                assertThat(injector.getExistingBinding(Key.get(BrokenCircularB.class))).isNull();
                return null;
              };
        });
  }

  @Test
  public void jitDisabledChild_getBinding_returnsParentPublishedJit() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<ParentJit> parentKey = Key.get(ParentJit.class);
    var unused = parent.getInstance(parentKey);
    Injector child = createJitDisabledChild(parent);

    Binding<ParentJit> binding = child.getBinding(ParentJit.class);

    assertThat(binding).isNotNull();
    assertThat(parent.getJitBindingData().getPublishedJitBinding(parentKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_getExistingBinding_returnsParentPublishedJit() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<ParentJit> parentKey = Key.get(ParentJit.class);
    var unused = parent.getInstance(parentKey);
    Injector child = createJitDisabledChild(parent);

    Binding<ParentJit> existing = child.getExistingBinding(parentKey);

    assertThat(existing).isNotNull();
    assertThat(parent.getJitBindingData().getPublishedJitBinding(parentKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_getProvider_rejectsParentPublishedJit() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<ParentJit> parentKey = Key.get(ParentJit.class);
    var unused = parent.getInstance(parentKey);
    Injector child = createJitDisabledChild(parent);

    assertThrows(ConfigurationException.class, () -> child.getProvider(ParentJit.class));
    assertThat(parent.getJitBindingData().getPublishedJitBinding(parentKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_getInstance_rejectsParentPublishedJit() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<ParentJit> parentKey = Key.get(ParentJit.class);
    var unused = parent.getInstance(parentKey);
    Injector child = createJitDisabledChild(parent);

    assertThrows(ConfigurationException.class, () -> child.getInstance(ParentJit.class));
    assertThat(parent.getJitBindingData().getPublishedJitBinding(parentKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_getMembersInjector_rejectsParentPublishedJit() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<ParentJit> parentKey = Key.get(ParentJit.class);
    var unused = parent.getInstance(parentKey);
    Injector child = createJitDisabledChild(parent);

    assertThrows(
        ConfigurationException.class, () -> child.getMembersInjector(ParentJitFieldHolder.class));
    assertThat(parent.getJitBindingData().getPublishedJitBinding(parentKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_allowsConvertedConstantPublishedInParent() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<Integer> portKey = Key.get(Integer.class, Names.named("port"));
    var unused = parent.getInstance(portKey);
    Injector child = createJitDisabledChild(parent);

    assertThat(child.getInstance(portKey)).isEqualTo(8080);
    assertThat(parent.getJitBindingData().getPublishedJitBinding(portKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_allowsTypeLiteralPublishedInParent() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<TypeLiteral<ParentJit>> typeLiteralKey = new Key<TypeLiteral<ParentJit>>() {};
    var unused = parent.getInstance(typeLiteralKey);
    Injector child = createJitDisabledChild(parent);

    assertThat(child.getInstance(typeLiteralKey)).isEqualTo(TypeLiteral.get(ParentJit.class));
    assertThat(parent.getJitBindingData().getPublishedJitBinding(typeLiteralKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_allowsMembersInjectorPublishedInParent() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<MembersInjector<ParentJit>> membersInjectorKey = new Key<MembersInjector<ParentJit>>() {};
    var unused = parent.getInstance(membersInjectorKey);
    Injector child = createJitDisabledChild(parent);

    assertThat(child.getInstance(membersInjectorKey)).isNotNull();
    assertThat(parent.getJitBindingData().getPublishedJitBinding(membersInjectorKey)).isNotNull();
  }

  @Test
  public void jitDisabledChild_allowsProviderPublishedInParent() {
    InjectorImpl parent = createParentWithPortConstant();
    Key<Provider<ParentJit>> providerKey = new Key<Provider<ParentJit>>() {};
    var unused = parent.getInstance(providerKey).get();
    Injector child = createJitDisabledChild(parent);

    assertThat(child.getInstance(providerKey).get()).isNotNull();
    assertThat(parent.getJitBindingData().getPublishedJitBinding(providerKey)).isNotNull();
  }

  @Test
  public void childFallbackJitBindingPublishesOnlyInChild() {
    InjectorImpl parent = (InjectorImpl) Guice.createInjector();
    InjectorImpl child =
        (InjectorImpl)
            parent.createChildInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindConstant().annotatedWith(Names.named("childOnly")).to("child-secret");
                  }
                });

    ChildOnlyJit instance = child.getInstance(ChildOnlyJit.class);
    assertThat(instance.secret).isEqualTo("child-secret");
    assertThat(child.getJitBindingData().getPublishedJitBinding(Key.get(ChildOnlyJit.class)))
        .isNotNull();
    assertThat(parent.getJitBindingData().getPublishedJitBinding(Key.get(ChildOnlyJit.class)))
        .isNull();
    assertThat(parent.getExistingBinding(Key.get(ChildOnlyJit.class))).isNull();
  }

  @Test
  public void annotationFallbackToUninitializedExplicitConstructorBindingIsPublished()
      throws Exception {
    Key<ExplicitCtorTarget> attrKey = Key.get(ExplicitCtorTarget.class, Names.named("attr"));
    Key<Optional<ExplicitCtorTarget>> optionalAttrKey =
        new Key<Optional<ExplicitCtorTarget>>(Names.named("attr")) {};

    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    try {
                      bind(ExplicitCtorTarget.class)
                          .annotatedWith(Named.class)
                          .toConstructor(ExplicitCtorTarget.class.getDeclaredConstructor());
                    } catch (NoSuchMethodException e) {
                      throw new AssertionError(e);
                    }
                    // Triggers LookupBindingProcessor -> key.withoutAttributes() fallback while the
                    // explicit toConstructor binding is still uninitialized.
                    var unused = binder().getMembersInjector(ExplicitCtorHolder.class);
                    OptionalBinder.newOptionalBinder(binder(), attrKey);
                  }
                });

    assertThat(injector.getExistingBinding(attrKey)).isNotNull();
    assertThat(injector.getAllBindings()).containsKey(attrKey);
    assertThat(injector.getJitBindingData().getPublishedJitBinding(attrKey)).isNotNull();
    assertThat(injector.getInstance(optionalAttrKey)).isPresent();
    ExplicitCtorHolder holder = new ExplicitCtorHolder();
    injector.injectMembers(holder);
    assertThat(holder.target).isNotNull();
  }

  @Test
  public void isLoadingDeferral_failingDepWhileConstructorLoading_rollsBackAfterStackUnwinds()
      throws Exception {
    CountDownLatch afterDeferredCleanup = new CountDownLatch(1);
    CountDownLatch readerCheckedUnpublished = new CountDownLatch(1);
    Key<LoadingOuter> outerKey = Key.get(LoadingOuter.class);
    Key<LoadingInner> innerKey = Key.get(LoadingInner.class);
    AtomicReference<InjectorImpl> injectorRef = new AtomicReference<>();
    AtomicReference<Boolean> deferredFailedDuringInit = new AtomicReference<>();
    AtomicReference<Boolean> deferredStagedDuringInit = new AtomicReference<>();
    InjectorImpl injector =
        (InjectorImpl)
            Guice.createInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindListener(
                        Matchers.only(TypeLiteral.get(AfterFailureProbe.class)),
                        new TypeListener() {
                          @Override
                          public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                            InjectorImpl current = injectorRef.get();
                            deferredFailedDuringInit.set(
                                current.getJitBindingData().isFailedJitBinding(outerKey));
                            deferredStagedDuringInit.set(
                                current.getJitBindingData().getJitBinding(outerKey) != null);
                            afterDeferredCleanup.countDown();
                            try {
                              assertThat(readerCheckedUnpublished.await(10, SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(e);
                            }
                          }
                        });
                  }
                });
    injectorRef.set(injector);

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<ConfigurationException> creatorFuture =
          executor.submit(() ->
              assertThrows(ConfigurationException.class, () -> injector.getInstance(outerKey)));
      assertThat(afterDeferredCleanup.await(10, SECONDS)).isTrue();

      Future<Void> readerFuture =
          executor.submit(() -> {
            assertThat(injector.getJitBindingData().getPublishedJitBinding(outerKey)).isNull();
            assertThat(injector.getJitBindingData().getPublishedJitBinding(innerKey)).isNull();
            readerCheckedUnpublished.countDown();
            return null;
          });

      assertThat(creatorFuture.get(10, SECONDS)).isNotNull();
      readerFuture.get(10, SECONDS);
      assertThat(deferredFailedDuringInit.get()).isTrue();
      assertThat(deferredStagedDuringInit.get()).isTrue();
      assertThat(injector.getExistingBinding(outerKey)).isNull();
      assertThat(injector.getExistingBinding(innerKey)).isNull();
      assertThat(injector.getJitBindingData().getPublishedJitBinding(outerKey)).isNull();
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void threeLevelHierarchy_sharesRootLockAndPublishesLockFree() {
    InjectorImpl grandparent =
        (InjectorImpl)
            Guice.createInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindConstant().annotatedWith(Names.named("msg")).to("gp");
                  }
                });
    InjectorImpl parent =
        (InjectorImpl)
            grandparent.createChildInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindConstant().annotatedWith(Names.named("childOnly")).to("p");
                  }
                });
    InjectorImpl child =
        (InjectorImpl)
            parent.createChildInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindConstant().annotatedWith(Names.named("grandchildOnly")).to("gc");
                  }
                });

    assertThat(child.getJitBindingData().lock())
        .isSameInstanceAs(grandparent.getJitBindingData().lock());
    assertThat(child.getInstance(SlowInitJit.class).value).isEqualTo("gp");
    assertThat(grandparent.getJitBindingData().getPublishedJitBinding(Key.get(SlowInitJit.class)))
        .isNotNull();
    assertThat(child.getInstance(ChildOnlyJit.class).secret).isEqualTo("p");
    assertThat(parent.getJitBindingData().getPublishedJitBinding(Key.get(ChildOnlyJit.class)))
        .isNotNull();
    assertThat(grandparent.getJitBindingData().getPublishedJitBinding(Key.get(ChildOnlyJit.class)))
        .isNull();
    assertThat(child.getInstance(GrandchildOnlyJit.class).secret).isEqualTo("gc");
    assertThat(child.getJitBindingData().getPublishedJitBinding(Key.get(GrandchildOnlyJit.class)))
        .isNotNull();
    assertThat(parent.getJitBindingData().getPublishedJitBinding(Key.get(GrandchildOnlyJit.class)))
        .isNull();
    assertThat(
            grandparent
                .getJitBindingData()
                .getPublishedJitBinding(Key.get(GrandchildOnlyJit.class)))
        .isNull();
  }

  @Test
  public void threeLevelHierarchy_multiLevelDirtyStagedFlushesAllLevelsOnOutermostExit() {
    InjectorJitBindingData grandparent = new InjectorJitBindingData(Optional.empty());
    InjectorJitBindingData parent = new InjectorJitBindingData(Optional.of(grandparent));
    InjectorJitBindingData child = new InjectorJitBindingData(Optional.of(parent));
    Key<ParentJit> gpKey = Key.get(ParentJit.class);
    BindingImpl<ParentJit> gpBinding = rootJitBinding(gpKey);
    Key<DirectPublishedJit> pKey = Key.get(DirectPublishedJit.class);
    BindingImpl<DirectPublishedJit> pBinding = rootJitBinding(pKey);
    Key<ChildOnlyJit> cKey = Key.get(ChildOnlyJit.class);
    BindingImpl<ChildOnlyJit> cBinding = childOnlyJitBinding();

    synchronized (child.lock()) {
      child.beginJitCreation();
      grandparent.putJitBinding(gpKey, gpBinding);
      parent.putJitBinding(pKey, pBinding);
      child.putJitBinding(cKey, cBinding);
      assertThat(grandparent.getPublishedJitBinding(gpKey)).isNull();
      assertThat(parent.getPublishedJitBinding(pKey)).isNull();
      assertThat(child.getPublishedJitBinding(cKey)).isNull();

      child.endJitCreation();

      assertThat(grandparent.getPublishedJitBinding(gpKey)).isSameInstanceAs(gpBinding);
      assertThat(parent.getPublishedJitBinding(pKey)).isSameInstanceAs(pBinding);
      assertThat(child.getPublishedJitBinding(cKey)).isSameInstanceAs(cBinding);
    }
  }

  private static <T> BindingImpl<T> rootJitBinding(Key<T> key) {
    return ((InjectorImpl) Guice.createInjector()).getBinding(key);
  }

  private static BindingImpl<ChildOnlyJit> childOnlyJitBinding() {
    return ((InjectorImpl)
            Guice.createInjector(
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bindConstant().annotatedWith(Names.named("childOnly")).to("v");
                  }
                }))
        .getBinding(Key.get(ChildOnlyJit.class));
  }

  private static InjectorImpl createParentWithPortConstant() {
    return (InjectorImpl)
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bindConstant().annotatedWith(Names.named("port")).to("8080");
              }
            });
  }

  private static Injector createJitDisabledChild(InjectorImpl parent) {
    return parent.createChildInjector(
        new AbstractModule() {
          @Override
          protected void configure() {
            binder().requireExplicitBindings();
          }
        });
  }

  private interface RoundFactory {
    ThreadTaskFactory createRound();
  }

  private interface ThreadTaskFactory {
    Callable<Void> createTask(int threadId, CyclicBarrier barrier);
  }

  private static void runConcurrentRounds(int rounds, int threads, RoundFactory roundFactory)
      throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < rounds; round++) {
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ThreadTaskFactory taskFactory = roundFactory.createRound();
        List<Callable<Void>> tasks = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
          tasks.add(taskFactory.createTask(t, barrier));
        }
        for (Future<Void> f : executor.invokeAll(tasks, 30, SECONDS)) {
          assertThat(f.isDone()).isTrue();
          assertThat(f.isCancelled()).isFalse();
          f.get();
        }
      }
    } finally {
      executor.shutdownNow();
    }
  }
}
