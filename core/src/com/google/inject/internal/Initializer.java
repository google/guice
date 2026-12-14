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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.base.Preconditions;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.inject.Binding;
import com.google.inject.Key;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.CycleDetectingLock.CycleDetectingLockFactory;
import com.google.inject.spi.InjectionPoint;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Manages and injects instances at injector-creation time. This is made more complicated by
 * instances that request other instances while they're being injected. We overcome this by using
 * {@link Initializable}, which attempts to perform injection before use.
 *
 * @author jessewilson@google.com (Jesse Wilson)
 */
final class Initializer {

  /** Is set to true once {@link #validateOustandingInjections} is called. */
  private volatile boolean validationStarted = false;

  /**
   * Allows us to detect circular dependencies. It's only used during injectable reference
   * initialization. After initialization direct access through volatile field is used.
   */
  private final CycleDetectingLockFactory<Class<?>> cycleDetectingLockFactory =
      new CycleDetectingLockFactory<Class<?>>();

  /**
   * Instances that need injection during injector creation to a source that registered them. New
   * references added before {@link #validateOustandingInjections}. Cleared up in {@link
   * #injectAll}.
   */
  private final List<InjectableReference<?>> pendingInjections = Lists.newArrayList();

  /**
   * Map that guarantees that no instance would get two references. New references added before
   * {@link #validateOustandingInjections}. Cleared up in {@link #validateOustandingInjections}.
   */
  private final IdentityHashMap<Object, InjectableReference<?>> initializablesCache =
      Maps.newIdentityHashMap();

  /**
   * Captures an injector from the hierarchy so {@link #injectAll} can enter a context even if
   * static injection already initialized and cleared {@code pendingInjections.get(0)}. Cleared at
   * the end of {@link #injectAll}.
   */
  @Nullable private InjectorImpl injector;

  /**
   * Registers an instance for member injection when that step is performed.
   *
   * <p>Returns an {@link Optional} of the {@link Initializable} that was registered, or {@link
   * Optional#empty()} if no injection or listeners are required.
   *
   * @param instance an instance that optionally has members to be injected (each annotated
   *     with @Inject).
   * @param binding the binding that caused this initializable to be created, if it exists.
   * @param source the source location that this injection was requested
   */
  <T> Optional<Initializable<T>> requestInjection(
      InjectorImpl injector,
      @Nullable TypeLiteral<T> type,
      @Nullable T instance,
      @Nullable Binding<T> binding,
      Object source,
      Set<InjectionPoint> injectionPoints,
      Errors errors) {
    checkNotNull(source);
    Preconditions.checkState(
        !validationStarted, "Member injection could not be requested after validation is started");
    ProvisionListenerStackCallback<T> provisionCallback =
        binding == null ? null : injector.provisionListenerStore.get(binding);

    // short circuit if the object has no injections or listeners.
    if (instance == null
        || (injectionPoints.isEmpty()
            && !injector.membersInjectorStore.hasTypeListeners()
            && provisionCallback == null)) {
      return Optional.empty();
    }

    if (type == null) {
      @SuppressWarnings("unchecked") // the type of 'T' is a TypeLiteral<T>
      TypeLiteral<T> instanceType = TypeLiteral.get((Class<T>) instance.getClass());
      type = instanceType;
    }

    @SuppressWarnings("unchecked") // Map from T to InjectableReference<T>
    InjectableReference<T> cached = (InjectableReference<T>) initializablesCache.get(instance);
    if (cached != null) {
      if (!cached.type.equals(type)) {
        // Record the error, but proceed to capture as many errors as possible.
        errors.requestInjectionWithDifferentTypes(instance, cached.type, cached.source, type);
      }
      return Optional.of(cached);
    }

    InjectableReference<T> injectableReference =
        new InjectableReference<T>(
            injector,
            instance,
            type,
            binding == null ? null : binding.getKey(),
            provisionCallback,
            source,
            cycleDetectingLockFactory.create(instance.getClass()));
    if (this.injector == null) {
      this.injector = injector;
    }
    initializablesCache.put(instance, injectableReference);
    pendingInjections.add(injectableReference);
    return Optional.of(injectableReference);
  }

  /**
   * Prepares member injectors for all injected instances. This prompts Guice to do static analysis
   * on the injected instances.
   */
  void validateOustandingInjections(Errors errors) {
    validationStarted = true;
    initializablesCache.clear();
    for (InjectableReference<?> reference : pendingInjections) {
      try {
        reference.validate(errors);
      } catch (ErrorsException e) {
        errors.merge(e.getErrors());
      }
    }
  }

  /**
   * Performs creation-time injections on all objects that require it. Whenever fulfilling an
   * injection depends on another object that requires injection, we inject it first. If the two
   * instances are codependent (directly or transitively), ordering of injection is arbitrary.
   */
  void injectAll(final Errors errors) {
    Preconditions.checkState(validationStarted, "Validation should be done before injection");

    InjectorImpl currentInjector = this.injector;
    if (pendingInjections.isEmpty() || currentInjector == null) {
      pendingInjections.clear();
      this.injector = null;
      return;
    }
    // Note: it doesn't actually matter which injector we use here, since all injectors in a
    // hierarchy can share the same context and literally do share the same contextLocal.
    try (InternalContext context = currentInjector.enterContext()) {
      for (InjectableReference<?> reference : pendingInjections) {
        try {
          Object unused = reference.get(context);
        } catch (InternalProvisionException ipe) {
          errors.merge(ipe);
        }
      }
    }
    pendingInjections.clear();
    this.injector = null;
  }

  private enum InjectableReferenceState {
    NEW,
    VALIDATED,
    INJECTING,
    READY
  }

  private static final class InjectableReference<T> implements Initializable<T> {
    private volatile InjectableReferenceState state = InjectableReferenceState.NEW;
    @Nullable private volatile MembersInjectorImpl<T> membersInjector = null;

    @Nullable private InjectorImpl injector;
    private final T instance;
    @Nullable private TypeLiteral<T> type;
    @Nullable private Object source;
    @Nullable private Key<T> key;
    @Nullable private ProvisionListenerStackCallback<T> provisionCallback;
    @Nullable private volatile CycleDetectingLock<?> lock;

    InjectableReference(
        InjectorImpl injector,
        T instance,
        TypeLiteral<T> type,
        @Nullable Key<T> key,
        @Nullable ProvisionListenerStackCallback<T> provisionCallback,
        Object source,
        CycleDetectingLock<?> lock) {
      this.injector = injector;
      this.key = key; // possibly null!
      this.provisionCallback = provisionCallback; // possibly null!
      this.instance = checkNotNull(instance, "instance");
      this.type = checkNotNull(type, "type");
      this.source = checkNotNull(source, "source");
      this.lock = checkNotNull(lock, "lock");
    }

    public void validate(Errors errors) throws ErrorsException {
      membersInjector = injector.membersInjectorStore.get(type, errors.withSource(source));
      Preconditions.checkNotNull(
          membersInjector, "No membersInjector available for type: %s, from key: %s", type, key);
      state = InjectableReferenceState.VALIDATED;
    }

    @Override
    @Nullable
    public T getIfReady() {
      return state == InjectableReferenceState.READY ? instance : null;
    }

    /**
     * Reentrant. If {@code instance} was registered for injection at injector-creation time, this
     * method will ensure that all its members have been injected before returning.
     */
    @Override
    public T get(InternalContext context) throws InternalProvisionException {
      // skipping acquiring lock if initialization is already finished
      if (state == InjectableReferenceState.READY) {
        return instance;
      }
      CycleDetectingLock<?> currentLock = this.lock;
      if (currentLock == null) {
        // Safe publication: `state = READY` is a volatile write performed strictly before
        // `lock = null`, so observing `currentLock == null` happens-after injection finished.
        return instance;
      }

      // acquire lock for current binding to initialize an instance
      ListMultimap<?, ?> lockCycle = currentLock.lockOrDetectPotentialLocksCycle();
      if (!lockCycle.isEmpty()) {
        // Potential deadlock detected and creation lock is not taken.
        // According to injectAll()'s contract return non-initialized instance.

        // This condition should not be possible under the current Guice implementation.
        // This clause exists for defensive programming purposes.

        // Reasoning:
        // get() is called either directly from injectAll(), holds no locks and can not create
        // a cycle, or it is called through a singleton scope, which resolves deadlocks by itself.
        // Before calling get() object has to be requested for injection.
        // Initializer.requestInjection() is called either for constant object bindings, which wrap
        // creation into a Singleton scope, or from Binder.requestInjection(), which
        // has to use Singleton scope to reuse the same InjectableReference to potentially
        // create a lock cycle.
        return instance;
      }
      try {
        // lock acquired, current thread owns this instance initialization
        switch (state) {
          case READY:
            return instance;
          // When instance depends on itself in the same thread potential dead lock
          // is not detected. We have to prevent a stack overflow and we use
          // an "injecting" stage to short-circuit a call.
          case INJECTING:
            return instance;
          case VALIDATED:
            state = InjectableReferenceState.INJECTING;
            break;
          case NEW:
            throw new IllegalStateException("InjectableReference is not validated yet");
          default:
            throw new IllegalStateException("Unknown state: " + state);
        }
        // if in Stage.TOOL, we only want to inject & notify toolable injection points.
        // (otherwise we'll inject all of them)
        try {
          membersInjector.injectAndNotify(
              context, instance, provisionCallback, source, injector.options.stage == Stage.TOOL);
        } catch (InternalProvisionException ipe) {
          throw ipe.addSource(source);
        }
        // Mark instance as ready before clearing initialization-only metadata and `lock = null`
        // so any concurrent reader observing `state == READY` or `lock == null` sees fully
        // injected fields and never dereferences cleared fields.
        state = InjectableReferenceState.READY;
        injector = null;
        type = null;
        source = null;
        key = null;
        provisionCallback = null;
        membersInjector = null;
        lock = null;
        return instance;
      } finally {
        // always release our creation lock, even on failures
        currentLock.unlock();
      }
    }

    @Override
    public String toString() {
      return instance.toString();
    }
  }
}
