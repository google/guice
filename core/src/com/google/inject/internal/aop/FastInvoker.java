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

package com.google.inject.internal.aop;

import java.util.function.BiFunction;

/**
 * Abstract base class for generated {@code $$FastClassByGuice$$} invokers when the host class
 * loader and module can access Guice's {@link FastInvoker}.
 *
 * <p>Provides zero-array {@code invokevirtual} dispatch for 0..6 argument constructors and methods
 * while remaining a {@link BiFunction} for higher arities, {@code MethodHandle} fallbacks, and
 * cross-classloader/OSGi compatibility.
 *
 * <p>Must remain {@code public} with a {@code public} constructor and {@code public} {@code
 * invoke0..invoke6} methods because generated fast-classes are defined in the host class's package
 * (including as hidden nestmates).
 */
public abstract class FastInvoker implements BiFunction<Object, Object[], Object> {

  /** Maximum argument count supported by direct {@code invoke0..invoke6} methods. */
  public static final int MAX_ARITY = 6;

  private static final Object[] NO_ARGS = {};

  /** Creates a new {@link FastInvoker}. */
  public FastInvoker() {}

  /** Invokes the bound 0-argument constructor or method on {@code context}. */
  public Object invoke0(Object context) {
    return apply(context, NO_ARGS);
  }

  /** Invokes the bound 1-argument constructor or method on {@code context}. */
  public Object invoke1(Object context, Object arg0) {
    return apply(context, new Object[] {arg0});
  }

  /** Invokes the bound 2-argument constructor or method on {@code context}. */
  public Object invoke2(Object context, Object arg0, Object arg1) {
    return apply(context, new Object[] {arg0, arg1});
  }

  /** Invokes the bound 3-argument constructor or method on {@code context}. */
  public Object invoke3(Object context, Object arg0, Object arg1, Object arg2) {
    return apply(context, new Object[] {arg0, arg1, arg2});
  }

  /** Invokes the bound 4-argument constructor or method on {@code context}. */
  public Object invoke4(Object context, Object arg0, Object arg1, Object arg2, Object arg3) {
    return apply(context, new Object[] {arg0, arg1, arg2, arg3});
  }

  /** Invokes the bound 5-argument constructor or method on {@code context}. */
  public Object invoke5(
      Object context, Object arg0, Object arg1, Object arg2, Object arg3, Object arg4) {
    return apply(context, new Object[] {arg0, arg1, arg2, arg3, arg4});
  }

  /** Invokes the bound 6-argument constructor or method on {@code context}. */
  public Object invoke6(
      Object context,
      Object arg0,
      Object arg1,
      Object arg2,
      Object arg3,
      Object arg4,
      Object arg5) {
    return apply(context, new Object[] {arg0, arg1, arg2, arg3, arg4, arg5});
  }
}
