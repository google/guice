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

import com.google.errorprone.annotations.Keep;
import com.google.inject.internal.aop.FastInvoker;
import com.google.inject.spi.Dependency;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import javax.annotation.Nullable;

/** Resolves a single parameter, to be used in a constructor or method invocation. */
final class SingleParameterInjector<T> {
  private static final Object[] NO_ARGUMENTS = {};
  private static final MethodHandle[] NO_ARGUMENTS_HANDLES = {};
  private static final int MAX_CONSTANT_HOPS = 16;

  /** Identifies how {@link #invokeFast} wraps target exceptions to preserve Guice error parity. */
  enum FastInvokeKind {
    CONSTRUCTOR,
    METHOD,
    PROVIDER
  }

  /**
   * Private sentinel wrapper stored in {@link #cachedValueOrHandle} so the hot path distinguishes
   * cached constant values from non-cacheable bindings or compiled {@link MethodHandle}s in a
   * single exact-class pointer check, with zero collision even for user-bound {@link
   * MethodHandle}s.
   */
  private static final class NonConstantOrHandle {
    @Nullable final MethodHandle handle;

    NonConstantOrHandle(@Nullable MethodHandle handle) {
      this.handle = handle;
    }
  }

  private static final NonConstantOrHandle NOT_CACHEABLE = new NonConstantOrHandle(null);

  private static final VarHandle CACHED_VALUE_OR_HANDLE;

  static {
    try {
      CACHED_VALUE_OR_HANDLE =
          MethodHandles.lookup()
              .findVarHandle(SingleParameterInjector.class, "cachedValueOrHandle", Object.class);
    } catch (ReflectiveOperationException e) {
      throw new LinkageError("Failed to find cachedValueOrHandle field", e);
    }
  }

  private final Dependency<T> dependency;

  private final InternalFactory<? extends T> factory;

  // Reuses the existing single lazy slot with zero extra object footprint:
  // - When useMethodHandles=NO: lazily caches a non-null immutable constant value (published with
  //   setRelease/getAcquire for JMM safe publication on x86 and ARM64), or NOT_CACHEABLE once
  //   proven non-constant.
  // - When useMethodHandles=YES: caches a NonConstantOrHandle wrapping the compiled MethodHandle.
  @Keep private Object cachedValueOrHandle;

  SingleParameterInjector(Dependency<T> dependency, BindingImpl<? extends T> binding) {
    this.dependency = dependency;
    this.factory = binding.getInternalFactory();
  }

  /** Returns the dependency resolved by this parameter injector. */
  Dependency<T> getDependency() {
    return dependency;
  }

  /** Returns the underlying factory for this parameter dependency. */
  InternalFactory<? extends T> getFactory() {
    return factory;
  }

  @SuppressWarnings("unchecked") // Cached non-sentinel value was produced by factory for T.
  T inject(InternalContext context) throws InternalProvisionException {
    Object cached = CACHED_VALUE_OR_HANDLE.getAcquire(this);
    if (cached != null && cached.getClass() != NonConstantOrHandle.class) {
      return (T) cached;
    } else {
      return injectUncached(context, cached);
    }
  }

  private T injectUncached(InternalContext context, @Nullable Object cached)
      throws InternalProvisionException {
    if (cached != null) {
      // Already proven non-constant (NOT_CACHEABLE) or holds a compiled MethodHandle wrapper.
      Dependency<T> localDependency = dependency;
      try {
        return factory.get(context, localDependency, false);
      } catch (InternalProvisionException ipe) {
        throw ipe.addSource(localDependency);
      }
    } else {
      return injectSlow(context);
    }
  }

  @SuppressWarnings("ReferenceEquality") // Sentinel and exact-instance identity checks.
  private T injectSlow(InternalContext context) throws InternalProvisionException {
    Dependency<T> localDependency = dependency;
    T value;
    try {
      value = factory.get(context, localDependency, false);
    } catch (InternalProvisionException ipe) {
      throw ipe.addSource(localDependency);
    }
    if (!InternalFlags.getUseMethodHandlesOption()) {
      if (value == null) {
        CACHED_VALUE_OR_HANDLE.setRelease(this, NOT_CACHEABLE);
      } else {
        Object constant = factory.getConstantValueIfAvailable(MAX_CONSTANT_HOPS);
        if (constant == InternalFactory.NOT_CONSTANT) {
          CACHED_VALUE_OR_HANDLE.setRelease(this, NOT_CACHEABLE);
        } else if (constant != null && constant == value) {
          // Only cache when the factory confirms the exact returned reference is an initialized
          // non-proxy constant, preventing circular proxies from ever being cached.
          CACHED_VALUE_OR_HANDLE.setRelease(this, constant);
        }
      }
    }
    return value;
  }

  /**
   * Returns a method handle for the injection.
   *
   * <p>The returned handle has the type `(InternalContext)->Object`
   */
  MethodHandle getInjectHandle(LinkageContext context) {
    Object cached = CACHED_VALUE_OR_HANDLE.getAcquire(this);
    if (cached instanceof NonConstantOrHandle) {
      MethodHandle existing = ((NonConstantOrHandle) cached).handle;
      if (existing != null) {
        return existing;
      }
    }
    MethodHandle handle =
        InternalMethodHandles.catchInternalProvisionExceptionAndRethrowWithSource(
            MethodHandles.insertArguments(
                factory.getHandle(context, /* linked= */ false), 1, dependency),
            dependency);
    CACHED_VALUE_OR_HANDLE.setRelease(this, new NonConstantOrHandle(handle));
    return handle;
  }

  /**
   * Resolves {@code parameterInjectors} and invokes {@code invoker} without allocating an
   * intermediate {@code Object[]} array for 0..6 arguments.
   *
   * <p>Parameter resolution executes outside the target {@code try/catch} so dependency {@link
   * InternalProvisionException}s propagate directly, while any {@link Throwable} thrown by the
   * target constructor or method (including {@link InternalProvisionException}) is wrapped
   * identically to reflective {@link java.lang.reflect.InvocationTargetException} handling.
   */
  static Object invokeFast(
      FastInvoker invoker,
      @Nullable Object receiver,
      InternalContext context,
      @Nullable SingleParameterInjector<?>[] parameterInjectors,
      FastInvokeKind errorKind,
      @Nullable Object source)
      throws InternalProvisionException {
    int arity = parameterInjectors == null ? 0 : parameterInjectors.length;
    switch (arity) {
      case 0:
        try {
          return invoker.invoke0(receiver);
        } catch (Throwable e) {
          throw wrapFastInvokeError(e, errorKind, source);
        }
      case 1:
        {
          Object a0 = parameterInjectors[0].inject(context);
          try {
            return invoker.invoke1(receiver, a0);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
      case 2:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          try {
            return invoker.invoke2(receiver, a0, a1);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
      case 3:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          Object a2 = parameterInjectors[2].inject(context);
          try {
            return invoker.invoke3(receiver, a0, a1, a2);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
      case 4:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          Object a2 = parameterInjectors[2].inject(context);
          Object a3 = parameterInjectors[3].inject(context);
          try {
            return invoker.invoke4(receiver, a0, a1, a2, a3);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
      default:
        return invokeFastMore(invoker, receiver, context, parameterInjectors, errorKind, source);
    }
  }

  private static Object invokeFastMore(
      FastInvoker invoker,
      @Nullable Object receiver,
      InternalContext context,
      SingleParameterInjector<?>[] parameterInjectors,
      FastInvokeKind errorKind,
      @Nullable Object source)
      throws InternalProvisionException {
    switch (parameterInjectors.length) {
      case 5:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          Object a2 = parameterInjectors[2].inject(context);
          Object a3 = parameterInjectors[3].inject(context);
          Object a4 = parameterInjectors[4].inject(context);
          try {
            return invoker.invoke5(receiver, a0, a1, a2, a3, a4);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
      case 6:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          Object a2 = parameterInjectors[2].inject(context);
          Object a3 = parameterInjectors[3].inject(context);
          Object a4 = parameterInjectors[4].inject(context);
          Object a5 = parameterInjectors[5].inject(context);
          try {
            return invoker.invoke6(receiver, a0, a1, a2, a3, a4, a5);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
      default:
        {
          Object[] parameters = getAll(context, parameterInjectors);
          try {
            return invoker.apply(receiver, parameters);
          } catch (Throwable e) {
            throw wrapFastInvokeError(e, errorKind, source);
          }
        }
    }
  }

  private static InternalProvisionException wrapFastInvokeError(
      Throwable cause, FastInvokeKind errorKind, @Nullable Object source) {
    switch (errorKind) {
      case CONSTRUCTOR:
        return InternalProvisionException.errorInjectingConstructor(cause).addSource(source);
      case METHOD:
        return InternalProvisionException.errorInjectingMethod(cause).addSource(source);
      case PROVIDER:
        // ProviderMethod.doProvision attaches getSource() in its outer catch so parameter,
        // provider, and nullability errors all record the provider source exactly once.
        return InternalProvisionException.errorInProvider(cause);
    }
    throw new AssertionError("Unexpected FastInvokeKind: " + errorKind);
  }

  // TODO(lukes): inline into callers to decrease stack depth

  /** Returns an array of parameter values. */
  static Object[] getAll(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
      throws InternalProvisionException {
    if (parameterInjectors == null || parameterInjectors.length == 0) {
      return NO_ARGUMENTS;
    }

    int size = parameterInjectors.length;
    Object[] parameters = new Object[size];

    // optimization: use manual for/each to save allocating an iterator here
    for (int i = 0; i < size; i++) {
      parameters[i] = parameterInjectors[i].inject(context);
    }
    return parameters;
  }

  /** Returns an array of handles for all parameters. */
  static MethodHandle[] getAllHandles(
      LinkageContext context, SingleParameterInjector<?>[] parameterInjectors) {
    if (parameterInjectors == null) {
      return NO_ARGUMENTS_HANDLES;
    }
    MethodHandle[] parameters = new MethodHandle[parameterInjectors.length];
    for (int i = 0; i < parameterInjectors.length; i++) {
      parameters[i] = parameterInjectors[i].getInjectHandle(context);
    }
    return parameters;
  }
}

