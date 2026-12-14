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
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import com.google.common.base.Optional;
import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.PrivateModule;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.ProvisionException;
import com.google.inject.Scope;
import com.google.inject.Singleton;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.aop.FastInvoker;
import com.google.inject.matcher.Matchers;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.ProvisionListener;
import java.io.InputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests {@link FastInvoker} 0..6-arg dispatch and {@link SingleParameterInjector} caching. */
@RunWith(JUnit4.class)
public final class FastInvokerAndParameterCacheTest {

  public static final class Ctor0 {
    @Inject
    Ctor0() {}
  }

  public static final class Ctor1Array {
    final Object[] items;

    @Inject
    @SuppressWarnings("AvoidObjectArrays") // Explicitly tests Object[] parameter injection.
    Ctor1Array(Object[] items) {
      this.items = items;
    }
  }

  public static final class Ctor2 {
    final String a;
    final int b;

    @Inject
    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    public Ctor2(@Named("s") String a, @Named("i") int b) {
      this.a = a;
      this.b = b;
    }
  }

  public static final class Ctor3 {
    final String a;
    final int b;
    final long c;

    @Inject
    Ctor3(@Named("s") String a, @Named("i") int b, @Named("l") long c) {
      this.a = a;
      this.b = b;
      this.c = c;
    }
  }

  public static final class Ctor4 {
    final String a;
    final int b;
    final long c;
    final double d;

    @Inject
    Ctor4(@Named("s") String a, @Named("i") int b, @Named("l") long c, @Named("d") double d) {
      this.a = a;
      this.b = b;
      this.c = c;
      this.d = d;
    }
  }

  public static final class Ctor5 {
    final String a;
    final int b;
    final long c;
    final double d;
    final boolean e;

    @Inject
    Ctor5(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e) {
      this.a = a;
      this.b = b;
      this.c = c;
      this.d = d;
      this.e = e;
    }
  }

  public static final class Ctor6 {
    final String a;
    final int b;
    final long c;
    final double d;
    final boolean e;
    final Object f;

    @Inject
    Ctor6(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f) {
      this.a = a;
      this.b = b;
      this.c = c;
      this.d = d;
      this.e = e;
      this.f = f;
    }
  }

  public static final class Ctor7 {
    final String sum;

    @Inject
    Ctor7(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f,
        @Named("ch") char g) {
      this.sum = a + ":" + b + ":" + c + ":" + d + ":" + e + ":" + f + ":" + g;
    }
  }

  public static final class MethodInjected {
    static final AtomicReference<String> staticResult = new AtomicReference<>();
    boolean zeroArgCalled;
    String result;
    String result6;
    String result7;

    MethodInjected() {}

    @Inject
    void setZero() {
      this.zeroArgCalled = true;
    }

    @Inject
    int setTwo(@Named("s") String a, @Named("i") int b) {
      this.result = a + b;
      return b;
    }

    @Inject
    static void setStatic(@Named("s") String a) {
      staticResult.set("static:" + a);
    }

    @Inject
    void setSix(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f) {
      this.result6 = a + ":" + b + ":" + c + ":" + d + ":" + e + ":" + f;
    }

    @Inject
    void setSeven(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f,
        @Named("ch") char g) {
      this.result7 = a + ":" + b + ":" + c + ":" + d + ":" + e + ":" + f + ":" + g;
    }
  }

  public static final class MultiArityModule extends AbstractModule {
    @Override
    protected void configure() {
      bind(String.class).annotatedWith(Names.named("s")).toInstance("hi");
      bind(Integer.class).annotatedWith(Names.named("i")).toInstance(7);
      bind(Long.class).annotatedWith(Names.named("l")).toInstance(99L);
      bind(Double.class).annotatedWith(Names.named("d")).toInstance(2.5);
      bind(Boolean.class).annotatedWith(Names.named("z")).toInstance(true);
      bind(Object.class).annotatedWith(Names.named("obj")).toInstance("OBJ");
      bind(Character.class).annotatedWith(Names.named("ch")).toInstance('X');
      bind(Object[].class).toInstance(new Object[] {"one", 2});
    }

    // Unannotated helper methods are not directly specialized in invoke1/invoke2 and fall back
    // through FastInvoker's default apply() trampoline delegation.
    public String helperA(String x) {
      return "helperA:" + x;
    }

    @Provides
    @Named("p0")
    String provide0() {
      return "p0";
    }

    public String helperB(String x, int y) {
      return x + y;
    }

    @Provides
    @Named("p1a")
    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    public String provide1a(@Named("s") String a) {
      return "1a:" + a;
    }

    @Provides
    @Named("p1b")
    static String provide1b(@Named("s") String a) {
      return "1b:" + a;
    }

    @Provides
    @Named("p1arr")
    @SuppressWarnings("AvoidObjectArrays") // Explicitly tests Object[] parameter injection.
    int provide1Array(Object[] items) {
      return items.length;
    }

    @Provides
    @Named("p2")
    String provide2(@Named("s") String a, @Named("i") int b) {
      return a + ":" + b;
    }

    @Provides
    @Named("p3")
    String provide3(@Named("s") String a, @Named("i") int b, @Named("l") long c) {
      return a + ":" + b + ":" + c;
    }

    @Provides
    @Named("p4")
    String provide4(
        @Named("s") String a, @Named("i") int b, @Named("l") long c, @Named("d") double d) {
      return a + ":" + b + ":" + c + ":" + d;
    }

    @Provides
    @Named("p5")
    String provide5(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e) {
      return a + ":" + b + ":" + c + ":" + d + ":" + e;
    }

    @Provides
    @Named("p6")
    String provide6(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f) {
      return a + ":" + b + ":" + c + ":" + d + ":" + e + ":" + f;
    }

    @Provides
    @Named("p7")
    String provide7(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f,
        @Named("ch") char g) {
      return a + ":" + b + ":" + c + ":" + d + ":" + e + ":" + f + ":" + g;
    }
  }

  private static FastInvoker newFallbackFastInvoker() {
    return new FastInvoker() {
      @Override
      public Object apply(Object target, Object[] args) {
        return "fallback:" + args.length + ":" + (args.length > 0 ? args[0] : "");
      }
    };
  }

  @Test
  public void staticMethodInjection_injectsConstantParameter() {
    MethodInjected.staticResult.set(null);

    Guice.createInjector(
        new MultiArityModule(), binder -> binder.requestStaticInjection(MethodInjected.class));

    assertThat(MethodInjected.staticResult.get()).isEqualTo("static:hi");
  }

  @Test
  public void fastConstructor_hostClass_returnsFastInvoker() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());

    BiFunction<Object, Object[], Object> fastCtor =
        BytecodeGen.fastConstructor(Ctor2.class.getConstructor(String.class, int.class));

    assertThat(fastCtor).isInstanceOf(FastInvoker.class);
  }

  @Test
  public void fastMethod_annotatedHostMethod_returnsFastInvoker() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Method provide1a = MultiArityModule.class.getMethod("provide1a", String.class);

    BiFunction<Object, Object[], Object> fastProvide1a = BytecodeGen.fastMethod(provide1a);

    assertThat(fastProvide1a).isInstanceOf(FastInvoker.class);
    assertThat(((FastInvoker) fastProvide1a).invoke1(new MultiArityModule(), "z"))
        .isEqualTo("1a:z");
  }

  @Test
  public void fastMethod_unannotatedHostMethod_isExcludedFromFastClass() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Method helperA = MultiArityModule.class.getMethod("helperA", String.class);

    assertThat(BytecodeGen.fastMethod(helperA)).isNull();
  }

  @Test
  public void fastInvokerDefaultInvoke0_delegatesToApply() {
    FastInvoker fallbackInvoker = newFallbackFastInvoker();

    assertThat(fallbackInvoker.invoke0(null)).isEqualTo("fallback:0:");
  }

  @Test
  public void fastInvokerDefaultInvoke1_delegatesToApply() {
    FastInvoker fallbackInvoker = newFallbackFastInvoker();

    assertThat(fallbackInvoker.invoke1(null, "z")).isEqualTo("fallback:1:z");
  }

  @Test
  public void fastInvokerDefaultInvoke6_delegatesToApply() {
    FastInvoker fallbackInvoker = newFallbackFastInvoker();

    assertThat(fallbackInvoker.invoke6(null, "a", "b", "c", "d", "e", "f"))
        .isEqualTo("fallback:6:a");
  }

  public static final class IsolatedClassLoaderTarget {
    @SuppressWarnings("UnnecessarilyVisible") // Public so isolated ClassLoader exercises FastClass.
    public IsolatedClassLoaderTarget() {}
  }

  private static final class IsolatedClassLoader extends ClassLoader {
    IsolatedClassLoader() {
      super(/* parent= */ null);
    }

    Class<?> defineTarget(String name, byte[] classBytes) {
      return defineClass(name, classBytes, 0, classBytes.length);
    }
  }

  @Test
  public void fastConstructor_isolatedClassLoaderWithoutFastInvoker_fallsBackToPlainBiFunction()
      throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    String resource = "FastInvokerAndParameterCacheTest$IsolatedClassLoaderTarget.class";
    byte[] bytes;
    try (InputStream in = FastInvokerAndParameterCacheTest.class.getResourceAsStream(resource)) {
      assertThat(in).isNotNull();
      bytes = in.readAllBytes();
    }
    IsolatedClassLoader isolatedLoader = new IsolatedClassLoader();
    Class<?> loaded = isolatedLoader.defineTarget(IsolatedClassLoaderTarget.class.getName(), bytes);
    BiFunction<Object, Object[], Object> fastCtor =
        BytecodeGen.fastConstructor(loaded.getConstructor());

    assertThat(fastCtor).isNotNull();
    assertThat(fastCtor).isNotInstanceOf(FastInvoker.class);
    assertThat(loaded.isInstance(fastCtor.apply(null, new Object[0]))).isTrue();
  }

  @Test
  public void fastConstructor_bootstrapClassLoader_fallsBackToPlainBiFunction() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());

    BiFunction<Object, Object[], Object> jdkFastCtor =
        BytecodeGen.fastConstructor(StringBuilder.class.getConstructor());

    assertThat(jdkFastCtor).isNotNull();
    assertThat(jdkFastCtor).isNotInstanceOf(FastInvoker.class);
    assertThat(jdkFastCtor.apply(null, new Object[0])).isInstanceOf(StringBuilder.class);
  }

  @Test
  public void constructorInjection_zeroArgs_injectsRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor0 first = injector.getInstance(Ctor0.class);
    Ctor0 second = injector.getInstance(Ctor0.class);
    Ctor0 third = injector.getInstance(Ctor0.class);

    assertThat(first).isNotNull();
    assertThat(second).isNotNull();
    assertThat(third).isNotNull();
  }

  @Test
  public void constructorInjection_oneObjectArrayArg_disambiguatesFromArgumentsArray() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor1Array first = injector.getInstance(Ctor1Array.class);
    Ctor1Array second = injector.getInstance(Ctor1Array.class);
    Ctor1Array third = injector.getInstance(Ctor1Array.class);

    assertThat(first.items).asList().containsExactly("one", 2);
    assertThat(second.items).asList().containsExactly("one", 2);
    assertThat(third.items).asList().containsExactly("one", 2);
  }

  @Test
  public void constructorInjection_twoArgs_injectsRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor2 first = injector.getInstance(Ctor2.class);
    Ctor2 second = injector.getInstance(Ctor2.class);
    Ctor2 third = injector.getInstance(Ctor2.class);

    assertThat(first.a).isEqualTo("hi");
    assertThat(first.b).isEqualTo(7);
    assertThat(second.a).isEqualTo("hi");
    assertThat(second.b).isEqualTo(7);
    assertThat(third.a).isEqualTo("hi");
    assertThat(third.b).isEqualTo(7);
  }

  @Test
  public void constructorInjection_threeArgs_injectsRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor3 first = injector.getInstance(Ctor3.class);
    Ctor3 second = injector.getInstance(Ctor3.class);
    Ctor3 third = injector.getInstance(Ctor3.class);

    for (Ctor3 instance : new Ctor3[] {first, second, third}) {
      assertThat(instance.a).isEqualTo("hi");
      assertThat(instance.b).isEqualTo(7);
      assertThat(instance.c).isEqualTo(99L);
    }
  }

  @Test
  public void constructorInjection_fourArgs_injectsRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor4 first = injector.getInstance(Ctor4.class);
    Ctor4 second = injector.getInstance(Ctor4.class);
    Ctor4 third = injector.getInstance(Ctor4.class);

    for (Ctor4 instance : new Ctor4[] {first, second, third}) {
      assertThat(instance.a).isEqualTo("hi");
      assertThat(instance.b).isEqualTo(7);
      assertThat(instance.c).isEqualTo(99L);
      assertThat(instance.d).isEqualTo(2.5);
    }
  }

  @Test
  public void constructorInjection_fiveArgs_injectsRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor5 first = injector.getInstance(Ctor5.class);
    Ctor5 second = injector.getInstance(Ctor5.class);
    Ctor5 third = injector.getInstance(Ctor5.class);

    for (Ctor5 instance : new Ctor5[] {first, second, third}) {
      assertThat(instance.a).isEqualTo("hi");
      assertThat(instance.b).isEqualTo(7);
      assertThat(instance.c).isEqualTo(99L);
      assertThat(instance.d).isEqualTo(2.5);
      assertThat(instance.e).isTrue();
    }
  }

  @Test
  public void constructorInjection_sixArgs_injectsRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor6 first = injector.getInstance(Ctor6.class);
    Ctor6 second = injector.getInstance(Ctor6.class);
    Ctor6 third = injector.getInstance(Ctor6.class);

    for (Ctor6 instance : new Ctor6[] {first, second, third}) {
      assertThat(instance.a).isEqualTo("hi");
      assertThat(instance.b).isEqualTo(7);
      assertThat(instance.c).isEqualTo(99L);
      assertThat(instance.d).isEqualTo(2.5);
      assertThat(instance.e).isTrue();
      assertThat(instance.f).isEqualTo("OBJ");
    }
  }

  @Test
  public void constructorInjection_sevenArgs_fallsBackToApplyRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    Ctor7 first = injector.getInstance(Ctor7.class);
    Ctor7 second = injector.getInstance(Ctor7.class);
    Ctor7 third = injector.getInstance(Ctor7.class);

    assertThat(first.sum).isEqualTo("hi:7:99:2.5:true:OBJ:X");
    assertThat(second.sum).isEqualTo("hi:7:99:2.5:true:OBJ:X");
    assertThat(third.sum).isEqualTo("hi:7:99:2.5:true:OBJ:X");
  }

  @Test
  public void methodInjection_zeroArgs_invokesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    MethodInjected first = injector.getInstance(MethodInjected.class);
    MethodInjected second = injector.getInstance(MethodInjected.class);
    MethodInjected third = injector.getInstance(MethodInjected.class);

    assertThat(first.zeroArgCalled).isTrue();
    assertThat(second.zeroArgCalled).isTrue();
    assertThat(third.zeroArgCalled).isTrue();
  }

  @Test
  public void methodInjection_twoArgs_invokesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    MethodInjected first = injector.getInstance(MethodInjected.class);
    MethodInjected second = injector.getInstance(MethodInjected.class);
    MethodInjected third = injector.getInstance(MethodInjected.class);

    assertThat(first.result).isEqualTo("hi7");
    assertThat(second.result).isEqualTo("hi7");
    assertThat(third.result).isEqualTo("hi7");
  }

  @Test
  public void methodInjection_sixArgs_invokesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    MethodInjected first = injector.getInstance(MethodInjected.class);
    MethodInjected second = injector.getInstance(MethodInjected.class);
    MethodInjected third = injector.getInstance(MethodInjected.class);

    assertThat(first.result6).isEqualTo("hi:7:99:2.5:true:OBJ");
    assertThat(second.result6).isEqualTo("hi:7:99:2.5:true:OBJ");
    assertThat(third.result6).isEqualTo("hi:7:99:2.5:true:OBJ");
  }

  @Test
  public void methodInjection_sevenArgs_fallsBackToApplyRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());

    MethodInjected first = injector.getInstance(MethodInjected.class);
    MethodInjected second = injector.getInstance(MethodInjected.class);
    MethodInjected third = injector.getInstance(MethodInjected.class);

    assertThat(first.result7).isEqualTo("hi:7:99:2.5:true:OBJ:X");
    assertThat(second.result7).isEqualTo("hi:7:99:2.5:true:OBJ:X");
    assertThat(third.result7).isEqualTo("hi:7:99:2.5:true:OBJ:X");
  }

  @Test
  public void providesMethod_zeroArgs_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p0"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("p0");
    assertThat(second).isEqualTo("p0");
    assertThat(third).isEqualTo("p0");
  }

  @Test
  public void providesMethod_oneArgInstance_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p1a"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("1a:hi");
    assertThat(second).isEqualTo("1a:hi");
    assertThat(third).isEqualTo("1a:hi");
  }

  @Test
  public void providesMethod_oneArgStatic_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p1b"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("1b:hi");
    assertThat(second).isEqualTo("1b:hi");
    assertThat(third).isEqualTo("1b:hi");
  }

  @Test
  public void providesMethod_oneObjectArrayArg_disambiguatesFromArgumentsArray() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<Integer> key = Key.get(Integer.class, Names.named("p1arr"));

    Integer first = injector.getInstance(key);
    Integer second = injector.getInstance(key);
    Integer third = injector.getInstance(key);

    assertThat(first).isEqualTo(2);
    assertThat(second).isEqualTo(2);
    assertThat(third).isEqualTo(2);
  }

  @Test
  public void providesMethod_twoArgs_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p2"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("hi:7");
    assertThat(second).isEqualTo("hi:7");
    assertThat(third).isEqualTo("hi:7");
  }

  @Test
  public void providesMethod_threeArgs_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p3"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("hi:7:99");
    assertThat(second).isEqualTo("hi:7:99");
    assertThat(third).isEqualTo("hi:7:99");
  }

  @Test
  public void providesMethod_fourArgs_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p4"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("hi:7:99:2.5");
    assertThat(second).isEqualTo("hi:7:99:2.5");
    assertThat(third).isEqualTo("hi:7:99:2.5");
  }

  @Test
  public void providesMethod_fiveArgs_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p5"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("hi:7:99:2.5:true");
    assertThat(second).isEqualTo("hi:7:99:2.5:true");
    assertThat(third).isEqualTo("hi:7:99:2.5:true");
  }

  @Test
  public void providesMethod_sixArgs_providesRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p6"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("hi:7:99:2.5:true:OBJ");
    assertThat(second).isEqualTo("hi:7:99:2.5:true:OBJ");
    assertThat(third).isEqualTo("hi:7:99:2.5:true:OBJ");
  }

  @Test
  public void providesMethod_sevenArgs_fallsBackToApplyRepeatedly() {
    Injector injector = Guice.createInjector(new MultiArityModule());
    Key<String> key = Key.get(String.class, Names.named("p7"));

    String first = injector.getInstance(key);
    String second = injector.getInstance(key);
    String third = injector.getInstance(key);

    assertThat(first).isEqualTo("hi:7:99:2.5:true:OBJ:X");
    assertThat(second).isEqualTo("hi:7:99:2.5:true:OBJ:X");
    assertThat(third).isEqualTo("hi:7:99:2.5:true:OBJ:X");
  }

  public static final class ThrowingCtor {
    @Inject
    ThrowingCtor(@Named("s") String s) throws InternalProvisionException {
      throw InternalProvisionException.create(ErrorId.OTHER, "ctor-ipe:" + s);
    }
  }

  public static final class ThrowingMethod {
    ThrowingMethod() {}

    @Inject
    void injectThrowingIpe(@Named("s") String s) throws InternalProvisionException {
      throw InternalProvisionException.create(ErrorId.OTHER, "method-ipe:" + s);
    }
  }

  public static final class FailingParamMethod {
    FailingParamMethod() {}

    @Inject
    void injectFailingParam(@Named("throwsRuntime") String unused) {}
  }

  public static final class NonNullConsumer {
    final String value;

    @Inject
    NonNullConsumer(@Named("returnsNull") String value) {
      this.value = value;
    }
  }

  public static final class ThrowingProvidesModule extends AbstractModule {
    @Override
    protected void configure() {
      bind(String.class).annotatedWith(Names.named("s")).toInstance("v");
      bind(String.class).annotatedWith(Names.named("nullVal")).toProvider(() -> null);
    }

    @Provides
    @Named("throwsIpe")
    String throwsIpe(@Named("s") String s) throws InternalProvisionException {
      throw InternalProvisionException.create(ErrorId.OTHER, "provider-ipe:" + s);
    }

    @Provides
    @Named("throwsRuntime")
    String throwsRuntime(@Named("s") String s) {
      throw new IllegalStateException("provider-boom:" + s);
    }

    @Provides
    @Named("returnsNull")
    String returnsNull() {
      return null;
    }

    @Provides
    @Named("consumesFailingParam")
    String consumesFailingParam(@Named("throwsRuntime") String s) {
      return s;
    }
  }

  @Test
  public void exceptionParity_constructorThrowsInternalProvisionException_wrapsConstructorError() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(ThrowingCtor.class));

    assertThat(thrown).hasMessageThat().contains("ErrorInjectingConstructor");
    assertThat(thrown).hasMessageThat().contains("ThrowingCtor");
    assertThat(thrown.getCause()).isInstanceOf(InternalProvisionException.class);
  }

  @Test
  public void exceptionParity_methodThrowsInternalProvisionException_wrapsMethodError() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(ThrowingMethod.class));

    assertThat(thrown).hasMessageThat().contains("ErrorInjectingMethod");
    assertThat(thrown).hasMessageThat().contains("injectThrowingIpe");
    assertThat(thrown.getCause()).isInstanceOf(InternalProvisionException.class);
  }

  public static final class FailingParamCtor {
    final String value;

    @Inject
    FailingParamCtor(@Named("throwsRuntime") String value) {
      this.value = value;
    }
  }

  @Test
  public void exceptionParity_constructorParamThrowsRuntime_propagatesWithoutConstructorWrapper() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(FailingParamCtor.class));

    assertThat(thrown).hasMessageThat().contains("provider-boom:v");
    assertThat(thrown).hasMessageThat().contains("FailingParamCtor");
    assertThat(thrown).hasMessageThat().doesNotContain("ErrorInjectingConstructor");
  }

  @Test
  public void exceptionParity_methodParamThrowsRuntime_propagatesWithoutMethodWrapper() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());

    ProvisionException thrown =
        assertThrows(
            ProvisionException.class, () -> injector.getInstance(FailingParamMethod.class));

    assertThat(thrown).hasMessageThat().contains("provider-boom:v");
    assertThat(thrown).hasMessageThat().contains("injectFailingParam");
    assertThat(thrown).hasMessageThat().doesNotContain("ErrorInjectingMethod");
  }

  @Test
  public void exceptionParity_providesThrowsRuntimeException_wrapsProviderError() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());
    Key<String> key = Key.get(String.class, Names.named("throwsRuntime"));

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(key));

    assertThat(thrown).hasMessageThat().contains("ErrorInCustomProvider");
    assertThat(thrown).hasMessageThat().contains("provider-boom:v");
    assertThat(thrown).hasMessageThat().contains("throwsRuntime");
  }

  @Test
  public void exceptionParity_providesThrowsIpeReflectionMode_wrapsProviderError() {
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());
    Key<String> key = Key.get(String.class, Names.named("throwsIpe"));

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(key));

    assertThat(thrown).hasMessageThat().contains("throwsIpe");
    assertThat(thrown).hasMessageThat().contains("ErrorInCustomProvider");
    assertThat(thrown.getCause()).isInstanceOf(InternalProvisionException.class);
  }

  @Test
  public void exceptionParity_providesThrowsIpeMethodHandlesMode_preservesMessage() {
    assumeTrue(InternalFlags.getUseMethodHandlesOption());
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());
    Key<String> key = Key.get(String.class, Names.named("throwsIpe"));

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(key));

    assertThat(thrown).hasMessageThat().contains("throwsIpe");
    assertThat(thrown).hasMessageThat().contains("provider-ipe:v");
  }

  @Test
  public void exceptionParity_providesReturnsNullForNonNullableParam_reportsNullError() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(NonNullConsumer.class));

    assertThat(thrown).hasMessageThat().contains("null returned by binding");
    assertThat(thrown).hasMessageThat().contains("returnsNull");
  }

  @Test
  public void exceptionParity_providesParamThrowsRuntime_propagatesWithProviderSource() {
    Injector injector = Guice.createInjector(new ThrowingProvidesModule());
    Key<String> key = Key.get(String.class, Names.named("consumesFailingParam"));

    ProvisionException thrown =
        assertThrows(ProvisionException.class, () -> injector.getInstance(key));

    assertThat(thrown).hasMessageThat().contains("provider-boom:v");
    assertThat(thrown).hasMessageThat().contains("consumesFailingParam");
  }

  public interface CircularA {
    CircularB getB();
  }

  public interface CircularB {
    CircularA getA();
  }

  public static final class CircularUnscopedHelper {
    final CircularA a;

    @Inject
    CircularUnscopedHelper(CircularA a) {
      this.a = a;
    }
  }

  @Singleton
  public static final class CircularAImpl implements CircularA {
    final CircularB b;

    @Inject
    CircularAImpl(CircularB b) {
      this.b = b;
    }

    @Override
    public CircularB getB() {
      return b;
    }
  }

  @Singleton
  public static final class CircularBImpl implements CircularB {
    final CircularUnscopedHelper helper;

    @Inject
    CircularBImpl(CircularUnscopedHelper helper) {
      this.helper = helper;
    }

    @Override
    public CircularA getA() {
      return helper.a;
    }
  }

  @Test
  public void constantCache_circularProxyOnFirstCall_neverCachedAcrossSubsequentCalls() {
    Injector injector =
        Guice.createInjector(
            Stage.DEVELOPMENT,
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(CircularA.class).to(CircularAImpl.class);
                bind(CircularB.class).to(CircularBImpl.class);
              }
            });

    // During CircularAImpl -> CircularBImpl -> CircularUnscopedHelper(CircularA), the parameter
    // injector for CircularUnscopedHelper receives a circular proxy on its initial call.
    CircularA a = injector.getInstance(CircularA.class);
    CircularUnscopedHelper c1 = injector.getInstance(CircularUnscopedHelper.class);
    CircularUnscopedHelper c2 = injector.getInstance(CircularUnscopedHelper.class);

    assertThat(BytecodeGen.isCircularProxy(a)).isFalse();
    assertThat(BytecodeGen.isCircularProxy(a.getB())).isFalse();
    assertThat(BytecodeGen.isCircularProxy(a.getB().getA())).isTrue();
    assertThat(c1.a).isSameInstanceAs(a);
    assertThat(c2.a).isSameInstanceAs(a);
    assertThat(BytecodeGen.isCircularProxy(c1.a)).isFalse();
  }

  public static final class MethodHandleConsumer {
    final MethodHandle mh;

    @Inject
    MethodHandleConsumer(MethodHandle mh) {
      this.mh = mh;
    }
  }

  public static final class InjectorConsumer {
    final Injector injector;

    @Inject
    InjectorConsumer(Injector injector) {
      this.injector = injector;
    }
  }

  public static final class ProviderConsumer {
    final Provider<String> provider;

    @Inject
    ProviderConsumer(@Named("str") Provider<String> provider) {
      this.provider = provider;
    }
  }

  public static final class ExposedConsumer {
    final String exposed;

    @Inject
    ExposedConsumer(@Named("exposed") String exposed) {
      this.exposed = exposed;
    }
  }

  public static final class DeepLinkedConsumer {
    final String deepLinked;

    @Inject
    DeepLinkedConsumer(@Named("hop20") String deepLinked) {
      this.deepLinked = deepLinked;
    }
  }

  public static final class JavaOptionalProviderConsumer {
    final java.util.Optional<Provider<String>> javaOptProvider;

    @Inject
    JavaOptionalProviderConsumer(
        @Named("optConst") java.util.Optional<Provider<String>> javaOptProvider) {
      this.javaOptProvider = javaOptProvider;
    }
  }

  public static final class GuavaOptionalProviderConsumer {
    final Optional<Provider<String>> guavaOptProvider;

    @Inject
    GuavaOptionalProviderConsumer(@Named("optConst") Optional<Provider<String>> guavaOptProvider) {
      this.guavaOptProvider = guavaOptProvider;
    }
  }

  @Test
  public void constantCache_userInjectedMethodHandle_returnsWithoutSentinelCollision() {
    MethodHandle identity = MethodHandles.identity(String.class);
    Injector injector =
        Guice.createInjector(binder -> binder.bind(MethodHandle.class).toInstance(identity));

    MethodHandleConsumer first = injector.getInstance(MethodHandleConsumer.class);
    MethodHandleConsumer second = injector.getInstance(MethodHandleConsumer.class);
    MethodHandleConsumer third = injector.getInstance(MethodHandleConsumer.class);

    assertThat(first.mh).isSameInstanceAs(identity);
    assertThat(second.mh).isSameInstanceAs(identity);
    assertThat(third.mh).isSameInstanceAs(identity);
  }

  @Test
  public void constantCache_injectorFactory_cachesRepeatedInjections() {
    Injector injector = Guice.createInjector();

    InjectorConsumer first = injector.getInstance(InjectorConsumer.class);
    InjectorConsumer second = injector.getInstance(InjectorConsumer.class);
    InjectorConsumer third = injector.getInstance(InjectorConsumer.class);

    assertThat(first.injector).isSameInstanceAs(injector);
    assertThat(second.injector).isSameInstanceAs(injector);
    assertThat(third.injector).isSameInstanceAs(injector);
  }

  @Test
  public void constantCache_providerFactory_cachesRepeatedInjections() {
    Injector injector =
        Guice.createInjector(binder ->
            binder.bind(String.class).annotatedWith(Names.named("str")).toInstance("hello"));

    ProviderConsumer first = injector.getInstance(ProviderConsumer.class);
    ProviderConsumer second = injector.getInstance(ProviderConsumer.class);
    ProviderConsumer third = injector.getInstance(ProviderConsumer.class);

    assertThat(first.provider.get()).isEqualTo("hello");
    assertThat(second.provider.get()).isEqualTo("hello");
    assertThat(third.provider.get()).isEqualTo("hello");
  }

  @Test
  public void constantCache_exposedKeyFactory_cachesRepeatedInjections() {
    Injector injector =
        Guice.createInjector(
            new PrivateModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("exposed")).toInstance("exp");
                expose(String.class).annotatedWith(Names.named("exposed"));
              }
            });

    ExposedConsumer first = injector.getInstance(ExposedConsumer.class);
    ExposedConsumer second = injector.getInstance(ExposedConsumer.class);
    ExposedConsumer third = injector.getInstance(ExposedConsumer.class);

    assertThat(first.exposed).isEqualTo("exp");
    assertThat(second.exposed).isEqualTo("exp");
    assertThat(third.exposed).isEqualTo("exp");
  }

  @Test
  public void constantCache_factoryProxyBeyondMaxConstantHops_fallsBackWithoutError() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                bind(String.class).annotatedWith(Names.named("hop0")).toInstance("deep");
                for (int i = 1; i <= 20; i++) {
                  bind(String.class)
                      .annotatedWith(Names.named("hop" + i))
                      .to(Key.get(String.class, Names.named("hop" + (i - 1))));
                }
              }
            });

    DeepLinkedConsumer first = injector.getInstance(DeepLinkedConsumer.class);
    DeepLinkedConsumer second = injector.getInstance(DeepLinkedConsumer.class);
    DeepLinkedConsumer third = injector.getInstance(DeepLinkedConsumer.class);

    assertThat(first.deepLinked).isEqualTo("deep");
    assertThat(second.deepLinked).isEqualTo("deep");
    assertThat(third.deepLinked).isEqualTo("deep");
  }

  @Test
  public void constantCache_optionalBinderJavaOptionalProvider_cachesRepeatedInjections() {
    Injector injector =
        Guice.createInjector(binder ->
            OptionalBinder.newOptionalBinder(binder, Key.get(String.class, Names.named("optConst")))
                .setDefault()
                .toInstance("opt-val"));

    JavaOptionalProviderConsumer first = injector.getInstance(JavaOptionalProviderConsumer.class);
    JavaOptionalProviderConsumer second = injector.getInstance(JavaOptionalProviderConsumer.class);
    JavaOptionalProviderConsumer third = injector.getInstance(JavaOptionalProviderConsumer.class);

    assertThat(first.javaOptProvider.get().get()).isEqualTo("opt-val");
    assertThat(second.javaOptProvider.get().get()).isEqualTo("opt-val");
    assertThat(third.javaOptProvider.get().get()).isEqualTo("opt-val");
  }

  @Test
  public void constantCache_optionalBinderGuavaOptionalProvider_cachesRepeatedInjections() {
    Injector injector =
        Guice.createInjector(binder ->
            OptionalBinder.newOptionalBinder(binder, Key.get(String.class, Names.named("optConst")))
                .setDefault()
                .toInstance("opt-val"));

    GuavaOptionalProviderConsumer first = injector.getInstance(GuavaOptionalProviderConsumer.class);
    GuavaOptionalProviderConsumer second =
        injector.getInstance(GuavaOptionalProviderConsumer.class);
    GuavaOptionalProviderConsumer third = injector.getInstance(GuavaOptionalProviderConsumer.class);

    assertThat(first.guavaOptProvider.get().get()).isEqualTo("opt-val");
    assertThat(second.guavaOptProvider.get().get()).isEqualTo("opt-val");
    assertThat(third.guavaOptProvider.get().get()).isEqualTo("opt-val");
  }

  public static final class OptionalDirectValueConsumer {
    final String value;

    @Inject
    OptionalDirectValueConsumer(@Named("opt") String value) {
      this.value = value;
    }
  }

  public static final class OptionalProviderValueConsumer {
    final java.util.Optional<Provider<String>> optProvider;

    @Inject
    OptionalProviderValueConsumer(@Named("opt") java.util.Optional<Provider<String>> optProvider) {
      this.optProvider = optProvider;
    }
  }

  @Test
  public void constantCache_optionalBinderDirectWithProvisionListener_invokesListenerEveryTime() {
    AtomicInteger listenerCalls = new AtomicInteger();
    Key<String> directKey = Key.get(String.class, Names.named("opt"));
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(binder(), directKey)
                    .setDefault()
                    .toInstance("default-val");
                bindListener(
                    Matchers.any(),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        if (provision.getBinding().getKey().equals(directKey)) {
                          listenerCalls.incrementAndGet();
                        }
                        provision.provision();
                      }
                    });
              }
            });

    OptionalDirectValueConsumer first = injector.getInstance(OptionalDirectValueConsumer.class);
    OptionalDirectValueConsumer second = injector.getInstance(OptionalDirectValueConsumer.class);
    OptionalDirectValueConsumer third = injector.getInstance(OptionalDirectValueConsumer.class);

    assertThat(first.value).isEqualTo("default-val");
    assertThat(second.value).isEqualTo("default-val");
    assertThat(third.value).isEqualTo("default-val");
    assertThat(listenerCalls.get()).isEqualTo(3);
  }

  @Test
  public void constantCache_optionalBinderProviderWithProvisionListener_invokesListenerEveryTime() {
    AtomicInteger listenerCalls = new AtomicInteger();
    Key<String> directKey = Key.get(String.class, Names.named("opt"));
    Key<java.util.Optional<Provider<String>>> optProviderKey =
        Key.get(new TypeLiteral<java.util.Optional<Provider<String>>>() {}, Names.named("opt"));
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Override
              protected void configure() {
                OptionalBinder.newOptionalBinder(binder(), directKey)
                    .setDefault()
                    .toInstance("default-val");
                bindListener(
                    Matchers.any(),
                    new ProvisionListener() {
                      @Override
                      public <T> void onProvision(ProvisionInvocation<T> provision) {
                        if (provision.getBinding().getKey().equals(optProviderKey)) {
                          listenerCalls.incrementAndGet();
                        }
                        provision.provision();
                      }
                    });
              }
            });

    OptionalProviderValueConsumer first = injector.getInstance(OptionalProviderValueConsumer.class);
    OptionalProviderValueConsumer second =
        injector.getInstance(OptionalProviderValueConsumer.class);
    OptionalProviderValueConsumer third = injector.getInstance(OptionalProviderValueConsumer.class);

    assertThat(first.optProvider.get().get()).isEqualTo("default-val");
    assertThat(second.optProvider.get().get()).isEqualTo("default-val");
    assertThat(third.optProvider.get().get()).isEqualTo("default-val");
    assertThat(listenerCalls.get()).isEqualTo(3);
  }

  public static final class UnscopedIntConsumer {
    final int unscoped;

    @Inject
    UnscopedIntConsumer(@Named("counter") int unscoped) {
      this.unscoped = unscoped;
    }
  }

  public static final class CustomScopedStringConsumer {
    final String customScoped;

    @Inject
    CustomScopedStringConsumer(@Named("scoped") String customScoped) {
      this.customScoped = customScoped;
    }
  }

  @Test
  public void constantCache_unscopedBinding_neverCached() {
    AtomicInteger counter = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Provides
              @Named("counter")
              int nextCount() {
                return counter.incrementAndGet();
              }
            });

    UnscopedIntConsumer first = injector.getInstance(UnscopedIntConsumer.class);
    UnscopedIntConsumer second = injector.getInstance(UnscopedIntConsumer.class);

    assertThat(first.unscoped).isEqualTo(1);
    assertThat(second.unscoped).isEqualTo(2);
  }

  @Test
  public void constantCache_customScopedBinding_neverCached() {
    AtomicReference<String> scopedValue = new AtomicReference<>("v1");
    Scope mutableScope =
        new Scope() {
          @Override
          public <T> Provider<T> scope(Key<T> key, Provider<T> unscoped) {
            @SuppressWarnings("unchecked") // Test scope only binds String.
            Provider<T> scoped = () -> (T) scopedValue.get();
            return scoped;
          }
        };
    Injector injector =
        Guice.createInjector(binder ->
            binder
                .bind(String.class)
                .annotatedWith(Names.named("scoped"))
                .toProvider(() -> "unused")
                .in(mutableScope));

    CustomScopedStringConsumer first = injector.getInstance(CustomScopedStringConsumer.class);
    scopedValue.set("v2");
    CustomScopedStringConsumer second = injector.getInstance(CustomScopedStringConsumer.class);

    assertThat(first.customScoped).isEqualTo("v1");
    assertThat(second.customScoped).isEqualTo("v2");
  }

  @Retention(RetentionPolicy.RUNTIME)
  public @interface Nullable {}

  public static final class NullableSingletonConsumer {
    @Nullable final String singletonNull;

    @Inject
    NullableSingletonConsumer(@Nullable @Named("nullSingleton") String singletonNull) {
      this.singletonNull = singletonNull;
    }
  }

  public static final class TogglingNullableConsumer {
    @Nullable final String togglingValue;

    @Inject
    TogglingNullableConsumer(@Nullable @Named("toggling") String togglingValue) {
      this.togglingValue = togglingValue;
    }
  }

  @Test
  public void constantCache_nullableSingletonReturningNull_returnsNullRepeatedly() {
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Provides
              @Singleton
              @Named("nullSingleton")
              @Nullable
              String provideNull() {
                return null;
              }
            });

    NullableSingletonConsumer first = injector.getInstance(NullableSingletonConsumer.class);
    NullableSingletonConsumer second = injector.getInstance(NullableSingletonConsumer.class);
    NullableSingletonConsumer third = injector.getInstance(NullableSingletonConsumer.class);

    assertThat(first.singletonNull).isNull();
    assertThat(second.singletonNull).isNull();
    assertThat(third.singletonNull).isNull();
  }

  @Test
  public void constantCache_nullableUnscopedReturningNullThenNonNull_observesUpdatedValues() {
    AtomicInteger toggleCalls = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            new AbstractModule() {
              @Provides
              @Named("toggling")
              @Nullable
              String provideToggling() {
                int n = toggleCalls.incrementAndGet();
                return n == 1 ? null : "non-null-" + n;
              }
            });

    TogglingNullableConsumer first = injector.getInstance(TogglingNullableConsumer.class);
    TogglingNullableConsumer second = injector.getInstance(TogglingNullableConsumer.class);
    TogglingNullableConsumer third = injector.getInstance(TogglingNullableConsumer.class);

    assertThat(first.togglingValue).isNull();
    assertThat(second.togglingValue).isEqualTo("non-null-2");
    assertThat(third.togglingValue).isEqualTo("non-null-3");
  }

  @Singleton
  public static final class ConcurrentSingleton {
    final int a;
    int nonFinalField;

    @Inject
    ConcurrentSingleton() {
      this.a = 42;
      this.nonFinalField = 99;
    }
  }

  public static final class ConcurrentConsumer {
    final ConcurrentSingleton singleton;

    @Inject
    ConcurrentConsumer(ConcurrentSingleton singleton) {
      this.singleton = singleton;
    }
  }

  @Test
  public void concurrentLazySingleton_publishesSafelyAcrossThreads() throws Exception {
    Injector injector = Guice.createInjector(Stage.DEVELOPMENT);
    Provider<ConcurrentConsumer> consumerProvider = injector.getProvider(ConcurrentConsumer.class);
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<ConcurrentSingleton>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                (Callable<ConcurrentSingleton>)
                    () -> {
                      start.await();
                      ConcurrentSingleton seen = null;
                      for (int j = 0; j < 200; j++) {
                        ConcurrentConsumer c = consumerProvider.get();
                        assertThat(c.singleton.a).isEqualTo(42);
                        assertThat(c.singleton.nonFinalField).isEqualTo(99);
                        seen = c.singleton;
                      }
                      return seen;
                    }));
      }
      start.countDown();
      ConcurrentSingleton first = futures.get(0).get();
      for (Future<ConcurrentSingleton> future : futures) {
        assertThat(future.get()).isSameInstanceAs(first);
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
