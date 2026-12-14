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

import static com.google.inject.internal.InternalMethodHandles.castReturnTo;
import static com.google.inject.internal.InternalMethodHandles.castReturnToObject;
import static java.lang.invoke.MethodType.methodType;

import com.google.common.collect.ImmutableMap;
import com.google.inject.internal.SingleParameterInjector.FastInvokeKind;
import com.google.inject.internal.aop.ClassBuilding;
import com.google.inject.internal.aop.FastInvoker;
import com.google.inject.spi.InjectionPoint;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.InaccessibleObjectException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import javax.annotation.Nullable;
import org.aopalliance.intercept.MethodInterceptor;

/**
 * Produces construction proxies that invoke the class constructor.
 *
 * @author crazybob@google.com (Bob Lee)
 */
final class DefaultConstructionProxyFactory<T> implements ConstructionProxyFactory<T> {

  private static final int MAX_SINGLE_USE_MH_PARAM_SLOTS = 253;

  private final InjectionPoint injectionPoint;

  /**
   * @param injectionPoint an injection point whose member is a constructor of {@code T}.
   */
  DefaultConstructionProxyFactory(InjectionPoint injectionPoint) {
    this.injectionPoint = injectionPoint;
  }

  @Override
  public ConstructionProxy<T> create() {
    @SuppressWarnings("unchecked") // the injection point is for a constructor of T
    final Constructor<T> constructor = (Constructor<T>) injectionPoint.getMember();

    if (InternalFlags.getUseMethodHandlesOption()) {
      MethodHandle target = InternalMethodHandles.unreflectConstructor(constructor);
      // If construction fails fall through to the fastclass approach which can
      // access more constructors.  See comments in ProviderMethod on how to change
      // Guice APIs to better support this.
      if (target != null) {
        return new MethodHandleProxy<T>(injectionPoint, constructor, target);
      }
    }

    if (InternalFlags.isBytecodeGenEnabled() && ClassBuilding.canFastInvoke(constructor)) {
      return new FastClassProxy<T>(injectionPoint, constructor);
    }
    BytecodeGen.setAccessibleIfNonPublic(constructor);
    return new ReflectiveProxy<T>(injectionPoint, constructor);
  }

  private abstract static class DefaultConstructorProxy<T> extends ConstructionProxy<T> {
    final InjectionPoint injectionPoint;
    final Constructor<T> constructor;

    DefaultConstructorProxy(InjectionPoint injectionPoint, Constructor<T> constructor) {
      this.injectionPoint = injectionPoint;
      this.constructor = constructor;
    }

    @Override
    public InjectionPoint getInjectionPoint() {
      return injectionPoint;
    }

    @Override
    public Constructor<T> getConstructor() {
      return constructor;
    }

    @Override
    public ImmutableMap<Method, List<MethodInterceptor>> getMethodInterceptors() {
      return ImmutableMap.of();
    }
  }

  /**
   * A {@link ConstructionProxy} that lazily generates a FastClass on first non-single-use
   * invocation (using {@link FastInvoker} zero-array dispatch for 0..6 arguments when supported)
   * and falls back to reflection if FastClass generation is unavailable.
   */
  private static final class FastClassProxy<T> extends DefaultConstructorProxy<T> {
    private volatile BiFunction<Object, Object[], Object> fastConstructor;

    FastClassProxy(InjectionPoint injectionPoint, Constructor<T> constructor) {
      super(injectionPoint, constructor);
    }

    private BiFunction<Object, Object[], Object> resolveFastConstructor() {
      BiFunction<Object, Object[], Object> fn = this.fastConstructor;
      if (fn == null) {
        fn = BytecodeGen.resolveFastMemberOrFallback(constructor);
        this.fastConstructor = fn;
      }
      return fn;
    }

    @Override
    @SuppressWarnings("unchecked") // FastInvoker returns an instance of T from constructor.
    T construct(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
        throws InternalProvisionException {
      BiFunction<Object, Object[], Object> fn = resolveFastConstructor();
      if (fn instanceof FastInvoker) {
        return (T)
            SingleParameterInjector.invokeFast(
                (FastInvoker) fn,
                /* receiver= */ null,
                context,
                parameterInjectors,
                FastInvokeKind.CONSTRUCTOR,
                injectionPoint);
      } else {
        return super.construct(context, parameterInjectors);
      }
    }

    @SuppressWarnings("unchecked") // Single-use MethodHandle was unreflected from Constructor<T>.
    @Override
    T constructSingleUse(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
        throws InternalProvisionException {
      if (this.fastConstructor != null) {
        return construct(context, parameterInjectors);
      }
      MethodHandle mh = unreflectConstructorSingleUse(constructor);
      if (mh != null) {
        return (T) constructWithMethodHandle(mh, context, parameterInjectors, injectionPoint);
      } else {
        Object[] parameters = SingleParameterInjector.getAll(context, parameterInjectors);
        try {
          return newInstanceSingleUseFallback(parameters);
        } catch (InvocationTargetException userException) {
          Throwable cause =
              userException.getCause() != null ? userException.getCause() : userException;
          throw errorInjectingConstructor(cause, injectionPoint);
        }
      }
    }

    @Override
    public T newInstance(Object... arguments) throws InvocationTargetException {
      return newInstanceReflectiveOrFast(resolveFastConstructor(), arguments);
    }

    @SuppressWarnings("unchecked") // Single-use MethodHandle was unreflected from Constructor<T>.
    @Override
    T newInstanceSingleUse(Object... arguments) throws InvocationTargetException {
      BiFunction<Object, Object[], Object> fn = this.fastConstructor;
      if (fn != null) {
        return newInstanceReflectiveOrFast(fn, arguments);
      }
      MethodHandle mh = unreflectConstructorSingleUse(constructor);
      if (mh != null) {
        return (T) invokeMethodHandle(mh, arguments);
      }
      return newInstanceSingleUseFallback(arguments);
    }

    private T newInstanceSingleUseFallback(Object... arguments) throws InvocationTargetException {
      try {
        BytecodeGen.setAccessibleIfNonPublic(constructor);
        return constructor.newInstance(arguments);
      } catch (InstantiationException e) {
        throw new AssertionError(e); // shouldn't happen, we know this is a concrete type
      } catch (InaccessibleObjectException | SecurityException | IllegalAccessException e) {
        // e.g. locked JPMS module or SecurityManager: fall back cleanly to FastClass generation.
        return newInstance(arguments);
      }
    }

    @SuppressWarnings("unchecked") // FastClass returns an instance of T from constructor.
    private T newInstanceReflectiveOrFast(
        BiFunction<Object, Object[], Object> fn, Object... arguments)
        throws InvocationTargetException {
      if (BytecodeGen.isReflectionFallback(fn)) {
        return newInstanceReflectively(constructor, arguments);
      } else {
        try {
          return (T) fn.apply(null, arguments);
        } catch (Throwable e) {
          throw new InvocationTargetException(e); // match JDK reflection behaviour
        }
      }
    }

    @Override
    public MethodHandle getConstructHandle(MethodHandle[] parameterHandles) {
      BiFunction<Object, Object[], Object> fn = resolveFastConstructor();
      MethodHandle handle;
      if (BytecodeGen.isReflectionFallback(fn)) {
        handle = InternalMethodHandles.newInstanceHandle(constructor);
      } else {
        handle =
            InternalMethodHandles.BIFUNCTION_APPLY_HANDLE
                .bindTo(fn)
                .asType(methodType(Object.class, Object.class, Object[].class));
        // (Object[])->Object
        handle = MethodHandles.insertArguments(handle, 0, (Object) null); // no receiver type.
      }
      // catch here so we don't catch errors from our parameters
      handle =
          InternalMethodHandles.catchErrorInConstructorAndRethrowWithSource(handle, injectionPoint);
      // (InternalContext)->Object
      return MethodHandles.filterArguments(
          handle, 0, InternalMethodHandles.buildObjectArrayFactory(parameterHandles));
    }
  }

  private static final class ReflectiveProxy<T> extends DefaultConstructorProxy<T> {
    ReflectiveProxy(InjectionPoint injectionPoint, Constructor<T> constructor) {
      super(injectionPoint, constructor);
    }

    @Override
    public T newInstance(Object... arguments) throws InvocationTargetException {
      return newInstanceReflectively(constructor, arguments);
    }

    @Override
    public MethodHandle getConstructHandle(MethodHandle[] parameterHandles) {
      // See comments in ProviderMethod on how this rarely happens and why it happens
      // (Object[])->Object
      var handle = InternalMethodHandles.newInstanceHandle(constructor);
      // Catch here so we don't catch errors from our parameters
      handle =
          InternalMethodHandles.catchErrorInConstructorAndRethrowWithSource(handle, injectionPoint);

      // (InternalContext)->Object
      handle =
          MethodHandles.filterArguments(
              handle, 0, InternalMethodHandles.buildObjectArrayFactory(parameterHandles));
      return handle;
    }
  }

  private static final class MethodHandleProxy<T> extends DefaultConstructorProxy<T> {
    final MethodHandle target;

    MethodHandleProxy(
        InjectionPoint injectionPoint, Constructor<T> constructor, MethodHandle target) {
      super(injectionPoint, constructor);
      // Fixed-arity prevents varargs constructors from re-wrapping an already-constructed array
      // arg.
      this.target = target.isVarargsCollector() ? target.asFixedArity() : target;
    }

    @SuppressWarnings("unchecked") // MethodHandle was unreflected from Constructor<T>.
    @Override
    T construct(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
        throws InternalProvisionException {
      return (T) constructWithMethodHandle(target, context, parameterInjectors, injectionPoint);
    }

    @Override
    T constructSingleUse(InternalContext context, SingleParameterInjector<?>[] parameterInjectors)
        throws InternalProvisionException {
      return construct(context, parameterInjectors);
    }

    @SuppressWarnings("unchecked") // MethodHandle was unreflected from Constructor<T>.
    @Override
    public T newInstance(Object... arguments) throws InvocationTargetException {
      return (T) invokeMethodHandle(target, arguments);
    }

    @Override
    public MethodHandle getConstructHandle(MethodHandle[] parameterHandles) {
      var type = target.type();
      // Adapt the parameter handles to the constructor signature.
      var typedHandles =
          IntStream.range(0, parameterHandles.length)
              .mapToObj(i -> castReturnTo(parameterHandles[i], type.parameterType(i)))
              .toArray(MethodHandle[]::new);
      // catch errors from the constructor
      var handle =
          InternalMethodHandles.catchErrorInConstructorAndRethrowWithSource(target, injectionPoint);
      handle = MethodHandles.filterArguments(handle, 0, typedHandles);
      handle = castReturnToObject(handle); // satisfy the signature of the factory type.
      return MethodHandles.permuteArguments(
          handle, InternalMethodHandles.ELEMENT_FACTORY_TYPE, new int[typedHandles.length]);
    }
  }

  /**
   * Resolves {@code parameterInjectors} and invokes fixed-arity constructor {@link MethodHandle}
   * {@code fixed} without allocating an intermediate {@code Object[]} array for 0..6 arguments.
   *
   * <p>Parameter resolution executes outside the target {@code try/catch} so dependency {@link
   * InternalProvisionException}s propagate directly, while any {@link Throwable} thrown by the
   * constructor body is wrapped identically to reflective construction.
   */
  private static Object constructWithMethodHandle(
      MethodHandle fixed,
      InternalContext context,
      SingleParameterInjector<?>[] parameterInjectors,
      InjectionPoint injectionPoint)
      throws InternalProvisionException {
    int arity = parameterInjectors == null ? 0 : parameterInjectors.length;
    switch (arity) {
      case 0:
        try {
          return fixed.invoke();
        } catch (Throwable e) {
          throw errorInjectingConstructor(e, injectionPoint);
        }
      case 1:
        {
          Object a0 = parameterInjectors[0].inject(context);
          try {
            return fixed.invoke(a0);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
          }
        }
      case 2:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          try {
            return fixed.invoke(a0, a1);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
          }
        }
      case 3:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          Object a2 = parameterInjectors[2].inject(context);
          try {
            return fixed.invoke(a0, a1, a2);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
          }
        }
      case 4:
        {
          Object a0 = parameterInjectors[0].inject(context);
          Object a1 = parameterInjectors[1].inject(context);
          Object a2 = parameterInjectors[2].inject(context);
          Object a3 = parameterInjectors[3].inject(context);
          try {
            return fixed.invoke(a0, a1, a2, a3);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
          }
        }
      default:
        return constructMoreWithMethodHandle(fixed, context, parameterInjectors, injectionPoint);
    }
  }

  private static Object constructMoreWithMethodHandle(
      MethodHandle fixed,
      InternalContext context,
      SingleParameterInjector<?>[] parameterInjectors,
      InjectionPoint injectionPoint)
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
            return fixed.invoke(a0, a1, a2, a3, a4);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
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
            return fixed.invoke(a0, a1, a2, a3, a4, a5);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
          }
        }
      default:
        {
          Object[] parameters = SingleParameterInjector.getAll(context, parameterInjectors);
          try {
            return fixed.invokeWithArguments(parameters);
          } catch (Throwable e) {
            throw errorInjectingConstructor(e, injectionPoint);
          }
        }
    }
  }

  /**
   * Unreflects {@code ctor} directly without touching {@link InternalMethodHandles}, so single-use
   * construction under {@code useMethodHandles=NO} does not trigger {@link InternalMethodHandles}'s
   * static initializer on cold start.
   */
  @Nullable
  private static MethodHandle unreflectConstructorSingleUse(Constructor<?> ctor) {
    int paramSlots =
        1; // Reserve 1 slot for `this` plus 2 for long/double (matching InternalMethodHandles).
    for (Class<?> param : ctor.getParameterTypes()) {
      paramSlots += (param == long.class || param == double.class) ? 2 : 1;
    }
    if (paramSlots > MAX_SINGLE_USE_MH_PARAM_SLOTS) {
      return null;
    }
    try {
      BytecodeGen.setAccessibleIfNonPublic(ctor);
      MethodHandle mh = MethodHandles.lookup().unreflectConstructor(ctor);
      return mh.isVarargsCollector() ? mh.asFixedArity() : mh;
    } catch (IllegalAccessException
        | IllegalArgumentException
        | SecurityException
        | InaccessibleObjectException e) {
      return null;
    }
  }

  private static <T> T newInstanceReflectively(Constructor<T> constructor, Object... arguments)
      throws InvocationTargetException {
    try {
      return constructor.newInstance(arguments);
    } catch (InstantiationException e) {
      throw new AssertionError(e); // shouldn't happen, we know this is a concrete type
    } catch (IllegalAccessException e) {
      throw new AssertionError(e); // a security manager is blocking us, we're hosed
    }
  }

  private static InternalProvisionException errorInjectingConstructor(
      Throwable cause, InjectionPoint injectionPoint) {
    return InternalProvisionException.errorInjectingConstructor(cause).addSource(injectionPoint);
  }

  private static Object invokeMethodHandle(MethodHandle mh, @Nullable Object... arguments)
      throws InvocationTargetException {
    int length = arguments == null ? 0 : arguments.length;
    try {
      switch (length) {
        case 0:
          return mh.invoke();
        case 1:
          return mh.invoke(arguments[0]);
        case 2:
          return mh.invoke(arguments[0], arguments[1]);
        case 3:
          return mh.invoke(arguments[0], arguments[1], arguments[2]);
        case 4:
          return mh.invoke(arguments[0], arguments[1], arguments[2], arguments[3]);
        case 5:
          return mh.invoke(arguments[0], arguments[1], arguments[2], arguments[3], arguments[4]);
        case 6:
          return mh.invoke(
              arguments[0], arguments[1], arguments[2], arguments[3], arguments[4], arguments[5]);
        default:
          return mh.invokeWithArguments(arguments);
      }
    } catch (Throwable e) {
      throw new InvocationTargetException(e); // match JDK reflection behaviour
    }
  }
}
