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

import static com.google.inject.internal.InternalMethodHandles.castReturnTo;
import static java.lang.invoke.MethodType.methodType;

import com.google.errorprone.annotations.Keep;
import com.google.inject.internal.InjectorImpl.JitLimitation;
import com.google.inject.spi.Dependency;
import com.google.inject.spi.InjectionPoint;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import javax.annotation.Nullable;

/** Sets an injectable field. */
final class SingleFieldInjector implements SingleMemberInjector {
  private static final int WARMUP_CALLS_BEFORE_METHOD_HANDLE = 1024;
  private static final Object REFLECTIVE_FALLBACK = new Object();
  private static final MethodType OBJECT_SETTER_TYPE =
      methodType(void.class, Object.class, Object.class);
  private static final VarHandle FAST_STATE;

  static {
    try {
      FAST_STATE =
          MethodHandles.lookup()
              .findVarHandle(SingleFieldInjector.class, "fastState", Object.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final class WarmupStep {
    final int index;

    WarmupStep(int index) {
      this.index = index;
    }
  }

  /**
   * Lazily initialized holder so injectors that never warm up an eligible field avoid allocating
   * steps.
   */
  private static final class WarmupSteps {
    static final WarmupStep[] steps = createSteps();

    private static WarmupStep[] createSteps() {
      WarmupStep[] created = new WarmupStep[WARMUP_CALLS_BEFORE_METHOD_HANDLE];
      Arrays.setAll(created, WarmupStep::new);
      return created;
    }
  }

  final Field field;
  final InjectionPoint injectionPoint;
  final Dependency<?> dependency;
  final InternalFactory<?> factory;

  /**
   * Lazy setter state packing the warmup counter and resolved {@link MethodHandle} into a single
   * slot (keeping {@link SingleFieldInjector} size unchanged). Transitions {@code null ->
   * WarmupSteps.steps[0..N-1] -> MethodHandle | REFLECTIVE_FALLBACK} monotonically via {@link
   * #FAST_STATE} CAS for safe publication across concurrent injections.
   */
  @Keep volatile Object fastState;

  public SingleFieldInjector(InjectorImpl injector, InjectionPoint injectionPoint, Errors errors)
      throws ErrorsException {
    this.injectionPoint = injectionPoint;
    this.field = (Field) injectionPoint.getMember();
    this.dependency = injectionPoint.getDependencies().get(0);

    // Ewwwww...
    field.setAccessible(true);
    factory =
        injector
            .getBindingOrThrow(dependency.getKey(), errors, JitLimitation.NO_JIT)
            .getInternalFactory();
  }

  @Override
  public InjectionPoint getInjectionPoint() {
    return injectionPoint;
  }

  @Override
  public void injectSingleUse(InternalContext context, Object o) throws InternalProvisionException {
    try {
      Object value = InternalFactory.peekInvariantValue(factory);
      if (value == null) {
        value = factory.get(context, dependency, /* linked= */ false);
      }
      field.set(o, value);
    } catch (InternalProvisionException e) {
      throw e.addSource(dependency);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e); // a security manager is blocking us, we're hosed
    }
  }

  @Override
  public void inject(InternalContext context, Object o) throws InternalProvisionException {
    try {
      Object value = InternalFactory.peekInvariantValue(factory);
      if (value == null) {
        value = factory.get(context, dependency, /* linked= */ false);
      }
      Object state = this.fastState;
      if (state instanceof MethodHandle) {
        try {
          ((MethodHandle) state).invokeExact(o, value);
          return;
        } catch (RuntimeException ignored) {
          // Fall back to Field.set() to preserve exact IllegalArgumentException / NPE semantics on
          // null-to-primitive writes, primitive widening, or incompatible receiver/value types.
        } catch (Error e) {
          throw e;
        } catch (Throwable t) {
          throw new AssertionError(t);
        }
      } else if (state != REFLECTIVE_FALLBACK) {
        advanceWarmupState(state);
      }
      field.set(o, value);
    } catch (InternalProvisionException e) {
      throw e.addSource(dependency);
    } catch (IllegalAccessException e) {
      throw new AssertionError(e); // a security manager is blocking us, we're hosed
    }
  }

  /**
   * Advances the warmup state machine so cold and non-eligible ({@code static}/{@code final}/{@code
   * volatile}) fields stay on {@link Field#set} without paying {@link
   * MethodHandles.Lookup#unreflectSetter} initialization cost.
   */
  private void advanceWarmupState(@Nullable Object state) {
    if (state == null) {
      Object initial = isMethodHandleSetterEligible() ? WarmupSteps.steps[0] : REFLECTIVE_FALLBACK;
      // CAS avoids resetting an already-advanced or terminal fastState under concurrent first
      // calls.
      boolean unused = FAST_STATE.compareAndSet(this, null, initial);
    } else if (state instanceof WarmupStep) {
      int next = ((WarmupStep) state).index + 1;
      Object updated =
          next < WarmupSteps.steps.length
              ? WarmupSteps.steps[next]
              : resolveFieldSetterOrFallback();
      // CAS avoids regressing a terminal MethodHandle or REFLECTIVE_FALLBACK under concurrent
      // warmup.
      boolean unused = FAST_STATE.compareAndSet(this, state, updated);
    }
  }

  private boolean isMethodHandleSetterEligible() {
    int modifiers = field.getModifiers();
    return !Modifier.isStatic(modifiers)
        && !Modifier.isFinal(modifiers)
        && !Modifier.isVolatile(modifiers);
  }

  private Object resolveFieldSetterOrFallback() {
    try {
      return MethodHandles.lookup().unreflectSetter(field).asType(OBJECT_SETTER_TYPE);
    } catch (IllegalAccessException | SecurityException | InaccessibleObjectException e) {
      return REFLECTIVE_FALLBACK;
    }
  }

  @Override
  public MethodHandle getInjectHandle(LinkageContext linkageContext) {
    // unreflect should always succeed due to the setAccessible call in the constructor.
    // (T, V)->void
    var handle = InternalMethodHandles.unreflectSetter(field);
    // Add an ignored receiver if there is no reciever parameter (aka it is a static field).
    if (Modifier.isStatic(field.getModifiers())) {
      handle = MethodHandles.dropArguments(handle, 0, Object.class);
    }
    // Catch and rethrow exceptions from our dependency factory.
    var injectHandle =
        InternalMethodHandles.catchInternalProvisionExceptionAndRethrowWithSource(
            MethodHandles.insertArguments(
                factory.getHandle(linkageContext, /* linked= */ false), 1, dependency),
            dependency);
    // We might need a boxing conversion or some other type conversion here to satisfy a generic.
    injectHandle = castReturnTo(injectHandle, handle.type().parameterType(1));
    // Call the injectHandle and pass it to the field handle.
    // (T, InternalContext)->void
    handle = MethodHandles.filterArguments(handle, 1, injectHandle);
    // (Object, InternalContext)->void
    handle = handle.asType(methodType(void.class, Object.class, InternalContext.class));
    return handle;
  }
}
