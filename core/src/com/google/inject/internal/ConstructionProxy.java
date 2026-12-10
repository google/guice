/*
 * Copyright (C) 2006 Google Inc.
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

import com.google.common.collect.ImmutableMap;
import com.google.inject.spi.InjectionPoint;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import org.aopalliance.intercept.MethodInterceptor;

/**
 * Proxies calls to a {@link java.lang.reflect.Constructor} for a class {@code T}.
 *
 * <p>Modeled as an abstract class rather than an interface so hot {@link #construct} calls use
 * {@code invokevirtual} instead of megamorphic {@code invokeinterface} dispatch.
 *
 * @author crazybob@google.com (Bob Lee)
 */
abstract class ConstructionProxy<T> {

  /** Constructs an instance of {@code T} for the given arguments. */
  abstract T newInstance(Object... arguments) throws InvocationTargetException;

  /**
   * Constructs a one-shot instance of {@code T} (e.g. for a {@code @Singleton} binding), avoiding
   * lazy FastClass bytecode generation when the FastClass has not already been generated.
   */
  T newInstanceSingleUse(Object... arguments) throws InvocationTargetException {
    return newInstance(arguments);
  }

  /**
   * Resolves {@code parameterInjectors} and constructs an instance of {@code T}.
   *
   * <p>Subclasses backed by {@link com.google.inject.internal.aop.FastInvoker} override this to
   * avoid allocating an intermediate {@code Object[]} argument array for 0..6 parameter
   * constructors.
   */
  T construct(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
      throws InternalProvisionException {
    Object[] parameters = SingleParameterInjector.getAll(context, parameterInjectors);
    try {
      return newInstance(parameters);
    } catch (InvocationTargetException userException) {
      Throwable cause = userException.getCause() != null ? userException.getCause() : userException;
      throw InternalProvisionException.errorInjectingConstructor(cause)
          .addSource(getInjectionPoint());
    }
  }

  /**
   * One-shot variant of {@link #construct} for single-use paths such as {@link SingletonScope}
   * initialization, avoiding FastClass generation when not already generated.
   */
  T constructSingleUse(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
      throws InternalProvisionException {
    Object[] parameters = SingleParameterInjector.getAll(context, parameterInjectors);
    try {
      return newInstanceSingleUse(parameters);
    } catch (InvocationTargetException userException) {
      Throwable cause = userException.getCause() != null ? userException.getCause() : userException;
      throw InternalProvisionException.errorInjectingConstructor(cause)
          .addSource(getInjectionPoint());
    }
  }

  /**
   * Returns the method handle for the constructor, using the supplied handles to provide
   * parameters.
   *
   * <p>The returned handle has {@link InternalMethodHandles#ELEMENT_FACTORY_TYPE} as its signature.
   */
  abstract MethodHandle getConstructHandle(MethodHandle[] parameterHandles);

  /** Returns the injection point for this constructor. */
  abstract InjectionPoint getInjectionPoint();

  /**
   * Returns the injected constructor. If the injected constructor is synthetic (such as generated
   * code for method interception), the natural constructor is returned.
   */
  abstract Constructor<T> getConstructor();

  /** Returns the interceptors applied to each method, in order of invocation. */
  abstract ImmutableMap<Method, List<MethodInterceptor>> getMethodInterceptors();
}
