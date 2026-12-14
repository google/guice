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

import com.google.inject.AbstractModule;
import com.google.inject.Binding;
import com.google.inject.ConfigurationException;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.MembersInjector;
import com.google.inject.PrivateModule;
import com.google.inject.Provider;
import com.google.inject.Provides;
import com.google.inject.ProvisionException;
import com.google.inject.Singleton;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.aop.ClassBuilding;
import com.google.inject.internal.aop.FastInvoker;
import com.google.inject.matcher.Matchers;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.spi.ExposedBinding;
import com.google.inject.spi.InjectionListener;
import com.google.inject.spi.InjectionPoint;
import com.google.inject.spi.ProvisionListener;
import com.google.inject.spi.TypeEncounter;
import com.google.inject.spi.TypeListener;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Tests for lazy FastClass generation, zero-{@code <clinit>} single/multi-member FastClasses,
 * annotated-method trimming, and single-use singleton construction/member injection paths.
 */
@RunWith(JUnit4.class)
public final class LazyFastClassAndSingleUseTest {

  @Retention(RetentionPolicy.RUNTIME)
  @interface Nullable {}

  @Retention(RetentionPolicy.RUNTIME)
  @interface CustomMethodAnnotation {}

  // --- FastClass structure & annotated-method trimming fixtures ---

  public static class SingleMemberHost {
    public final String value;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public SingleMemberHost(@Named("s") String value) {
      this.value = value;
    }

    public String unannotatedHelper(String arg) {
      return "unannotated:" + arg;
    }
  }

  public static class MultiMemberHost {
    public String ctorValue;
    public String methodValue;

    public MultiMemberHost(String ctorValue) {
      this.ctorValue = ctorValue;
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public void injectMethod(@Named("i") int i) {
      this.methodValue = "m:" + i;
    }

    @CustomMethodAnnotation
    public static int provideStatic(int x) {
      return x + 1;
    }

    public String unannotatedHelper(String s) {
      return s;
    }
  }

  public static class PrivateOnlyHost {
    private PrivateOnlyHost() {}

    public String unannotated() {
      return "x";
    }
  }

  public abstract static class GenericBase<T> {
    public abstract T transform(T input);
  }

  public static class AnnotatedBridgeSub extends GenericBase<String> {
    @Inject
    AnnotatedBridgeSub() {}

    @Override
    @CustomMethodAnnotation
    public String transform(String input) {
      return "t:" + input;
    }
  }

  // --- Single-use & lazy resolution fixtures ---

  public interface ServiceIface {
    String summary();
  }

  public interface ExposedIface {
    String exposedSummary();
  }

  @Singleton
  public static class SingleUseCtorService {
    public final String ctorArg;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public SingleUseCtorService(@Named("s") String ctorArg) {
      this.ctorArg = ctorArg;
    }
  }

  @Singleton
  public static class SingleUseService {
    @Inject
    @Named("s")
    public String fieldValue;

    public String methodValue;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public void setMethodValue(@Named("i") int i) {
      this.methodValue = "method:" + i;
    }
  }

  public static class LinkedSingletonImpl implements ServiceIface {
    public final String ctorArg;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public LinkedSingletonImpl(@Named("s") String ctorArg) {
      this.ctorArg = ctorArg;
    }

    @Override
    public String summary() {
      return "linked:" + ctorArg;
    }
  }

  public static class ExposedSingletonImpl implements ExposedIface {
    public final String ctorArg;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public ExposedSingletonImpl(@Named("s") String ctorArg) {
      this.ctorArg = ctorArg;
    }

    @Override
    public String exposedSummary() {
      return "exposed:" + ctorArg;
    }
  }

  public static class ToInstanceTarget {
    @Inject
    @Named("s")
    public String fieldValue;

    public String methodValue;
    public String varargsValue;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public void injectMethod(@Named("i") int i) {
      this.methodValue = "toInstance:" + i;
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public void injectVarargs(@Named("arr") String... items) {
      this.varargsValue = Arrays.toString(items);
    }
  }

  public static class UnscopedLazyService {
    public final String value;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public UnscopedLazyService(@Named("s") String value) {
      this.value = value;
    }
  }

  public static class UnscopedLazyMethodService {
    public String methodValue;

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public void injectMethod(@Named("i") int i) {
      this.methodValue = "unscoped:" + i;
    }
  }

  public static class UnusedLazyService {
    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public UnusedLazyService() {}
  }

  // --- Single-use constructor arities 0..7 and varargs fixtures ---

  @Singleton
  public static class S0 {
    @Inject
    S0() {}
  }

  @Singleton
  public static class S1 {
    public final String a;

    @Inject
    S1(@Named("s") String a) {
      this.a = a;
    }
  }

  @Singleton
  public static class S2 {
    public final String sum;

    @Inject
    S2(@Named("s") String a, @Named("i") int b) {
      this.sum = a + ":" + b;
    }
  }

  @Singleton
  public static class S3 {
    public final String sum;

    @Inject
    S3(@Named("s") String a, @Named("i") int b, @Named("l") long c) {
      this.sum = a + ":" + b + ":" + c;
    }
  }

  @Singleton
  public static class S4 {
    public final String sum;

    @Inject
    S4(@Named("s") String a, @Named("i") int b, @Named("l") long c, @Named("d") double d) {
      this.sum = a + ":" + b + ":" + c + ":" + d;
    }
  }

  @Singleton
  public static class S5 {
    public final String sum;

    @Inject
    S5(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e) {
      this.sum = a + ":" + b + ":" + c + ":" + d + ":" + e;
    }
  }

  @Singleton
  public static class S6 {
    public final String sum;

    @Inject
    S6(
        @Named("s") String a,
        @Named("i") int b,
        @Named("l") long c,
        @Named("d") double d,
        @Named("z") boolean e,
        @Named("obj") Object f) {
      this.sum = a + ":" + b + ":" + c + ":" + d + ":" + e + ":" + f;
    }
  }

  @Singleton
  public static class S7 {
    public final String sum;

    @Inject
    S7(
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

  @Singleton
  public static class VarargsSingleton {
    public final String[] items;

    @Inject
    VarargsSingleton(@Named("arr") String... items) {
      this.items = items;
    }
  }

  @Singleton
  public static class MultiArgVarargsSingleton {
    public final int count;
    public final String[] items;

    @Inject
    MultiArgVarargsSingleton(@Named("i") int count, @Named("arr") String... items) {
      this.count = count;
      this.items = items;
    }
  }

  @Singleton
  public static class NullableVarargsSingleton {
    @Nullable public final String[] items;

    @Inject
    NullableVarargsSingleton(@Nullable @Named("nullArr") String... items) {
      this.items = items;
    }
  }

  public static class UnscopedFieldDep {
    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Inject
    public UnscopedFieldDep() {}
  }

  @Singleton
  public static class SingleUseFieldHost {
    @Inject public UnscopedFieldDep dep;
  }

  @Singleton
  public static class WideSlotsSingleUseTarget {
    public final long sum;

    @Inject
    WideSlotsSingleUseTarget(
        @Named("l") long l0,
        @Named("l") long l1,
        @Named("l") long l2,
        @Named("l") long l3,
        @Named("l") long l4,
        @Named("l") long l5,
        @Named("l") long l6,
        @Named("l") long l7,
        @Named("l") long l8,
        @Named("l") long l9,
        @Named("l") long l10,
        @Named("l") long l11,
        @Named("l") long l12,
        @Named("l") long l13,
        @Named("l") long l14,
        @Named("l") long l15,
        @Named("l") long l16,
        @Named("l") long l17,
        @Named("l") long l18,
        @Named("l") long l19,
        @Named("l") long l20,
        @Named("l") long l21,
        @Named("l") long l22,
        @Named("l") long l23,
        @Named("l") long l24,
        @Named("l") long l25,
        @Named("l") long l26,
        @Named("l") long l27,
        @Named("l") long l28,
        @Named("l") long l29,
        @Named("l") long l30,
        @Named("l") long l31,
        @Named("l") long l32,
        @Named("l") long l33,
        @Named("l") long l34,
        @Named("l") long l35,
        @Named("l") long l36,
        @Named("l") long l37,
        @Named("l") long l38,
        @Named("l") long l39,
        @Named("l") long l40,
        @Named("l") long l41,
        @Named("l") long l42,
        @Named("l") long l43,
        @Named("l") long l44,
        @Named("l") long l45,
        @Named("l") long l46,
        @Named("l") long l47,
        @Named("l") long l48,
        @Named("l") long l49,
        @Named("l") long l50,
        @Named("l") long l51,
        @Named("l") long l52,
        @Named("l") long l53,
        @Named("l") long l54,
        @Named("l") long l55,
        @Named("l") long l56,
        @Named("l") long l57,
        @Named("l") long l58,
        @Named("l") long l59,
        @Named("l") long l60,
        @Named("l") long l61,
        @Named("l") long l62,
        @Named("l") long l63,
        @Named("l") long l64,
        @Named("l") long l65,
        @Named("l") long l66,
        @Named("l") long l67,
        @Named("l") long l68,
        @Named("l") long l69,
        @Named("l") long l70,
        @Named("l") long l71,
        @Named("l") long l72,
        @Named("l") long l73,
        @Named("l") long l74,
        @Named("l") long l75,
        @Named("l") long l76,
        @Named("l") long l77,
        @Named("l") long l78,
        @Named("l") long l79,
        @Named("l") long l80,
        @Named("l") long l81,
        @Named("l") long l82,
        @Named("l") long l83,
        @Named("l") long l84,
        @Named("l") long l85,
        @Named("l") long l86,
        @Named("l") long l87,
        @Named("l") long l88,
        @Named("l") long l89,
        @Named("l") long l90,
        @Named("l") long l91,
        @Named("l") long l92,
        @Named("l") long l93,
        @Named("l") long l94,
        @Named("l") long l95,
        @Named("l") long l96,
        @Named("l") long l97,
        @Named("l") long l98,
        @Named("l") long l99,
        @Named("l") long l100,
        @Named("l") long l101,
        @Named("l") long l102,
        @Named("l") long l103,
        @Named("l") long l104,
        @Named("l") long l105,
        @Named("l") long l106,
        @Named("l") long l107,
        @Named("l") long l108,
        @Named("l") long l109,
        @Named("l") long l110,
        @Named("l") long l111,
        @Named("l") long l112,
        @Named("l") long l113,
        @Named("l") long l114,
        @Named("l") long l115,
        @Named("l") long l116,
        @Named("l") long l117,
        @Named("l") long l118,
        @Named("l") long l119,
        @Named("l") long l120,
        @Named("l") long l121,
        @Named("l") long l122,
        @Named("l") long l123,
        @Named("l") long l124,
        @Named("l") long l125,
        @Named("i") int tail) {
      this.sum =
          l0 + l1 + l2 + l3 + l4 + l5 + l6 + l7 + l8 + l9 + l10 + l11 + l12 + l13 + l14 + l15 + l16
              + l17 + l18 + l19 + l20 + l21 + l22 + l23 + l24 + l25 + l26 + l27 + l28 + l29 + l30
              + l31 + l32 + l33 + l34 + l35 + l36 + l37 + l38 + l39 + l40 + l41 + l42 + l43 + l44
              + l45 + l46 + l47 + l48 + l49 + l50 + l51 + l52 + l53 + l54 + l55 + l56 + l57 + l58
              + l59 + l60 + l61 + l62 + l63 + l64 + l65 + l66 + l67 + l68 + l69 + l70 + l71 + l72
              + l73 + l74 + l75 + l76 + l77 + l78 + l79 + l80 + l81 + l82 + l83 + l84 + l85 + l86
              + l87 + l88 + l89 + l90 + l91 + l92 + l93 + l94 + l95 + l96 + l97 + l98 + l99 + l100
              + l101 + l102 + l103 + l104 + l105 + l106 + l107 + l108 + l109 + l110 + l111 + l112
              + l113 + l114 + l115 + l116 + l117 + l118 + l119 + l120 + l121 + l122 + l123 + l124
              + l125 + tail;
    }
  }

  // --- Exception, AOP, circular, and package-private fixtures ---

  public static class ThrowingCtorRuntime {
    @Inject
    ThrowingCtorRuntime(@Named("s") String unused) {
      throw new IllegalStateException("ctor-runtime");
    }
  }

  public static class ThrowingCtorChecked {
    @Inject
    ThrowingCtorChecked() throws IOException {
      throw new IOException("ctor-checked");
    }
  }

  public static class ThrowingCtorError {
    @Inject
    ThrowingCtorError() {
      throw new AssertionError("ctor-error");
    }
  }

  public static class ThrowingMethodHost {
    @Inject
    void fail(@Named("s") String unused) throws IOException {
      throw new IOException("method-checked");
    }
  }

  public static class FailingParamHost {
    @Inject
    FailingParamHost(@Named("failingParam") String unused) {}
  }

  @Singleton
  public static class AopInterceptedSingleton {
    @SuppressWarnings("UnnecessarilyVisible") // Public so Guice AOP enhancer can subclass it.
    @Inject
    public AopInterceptedSingleton() {}

    public String ping() {
      return "real";
    }
  }

  public interface CycleA {
    CycleB getB();
  }

  public interface CycleB {
    CycleA getA();
  }

  @Singleton
  public static class CycleAImpl implements CycleA {
    private final CycleB b;

    @Inject
    CycleAImpl(CycleB b) {
      this.b = b;
    }

    @Override
    public CycleB getB() {
      return b;
    }
  }

  @Singleton
  public static class CycleBImpl implements CycleB {
    private final CycleA a;

    @Inject
    CycleBImpl(CycleA a) {
      this.a = a;
    }

    @Override
    public CycleA getA() {
      return a;
    }
  }

  @Singleton
  static class PackagePrivateSingleton {
    final String value;

    @Inject
    PackagePrivateSingleton(@Named("s") String value) {
      this.value = value;
    }
  }

  @Singleton
  static class PackagePrivateMethodSingleton {
    String methodValue;

    @Inject
    void setMethod(@Named("i") int i) {
      this.methodValue = "pkg:" + i;
    }
  }

  public static class LazyProvidesModule extends AbstractModule {
    @Override
    protected void configure() {
      bind(String.class).annotatedWith(Names.named("s")).toInstance("hi");
      bind(Integer.class).annotatedWith(Names.named("i")).toInstance(42);
      bind(Long.class).annotatedWith(Names.named("l")).toInstance(99L);
      bind(Double.class).annotatedWith(Names.named("d")).toInstance(2.5);
      bind(Boolean.class).annotatedWith(Names.named("z")).toInstance(true);
      bind(Object.class).annotatedWith(Names.named("obj")).toInstance("OBJ");
      bind(Character.class).annotatedWith(Names.named("ch")).toInstance('Z');
      bind(String[].class).annotatedWith(Names.named("arr")).toInstance(new String[] {"a", "b"});
      bind(String[].class).annotatedWith(Names.named("nullArr")).toProvider(() -> null);
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Provides
    @Named("usedProvides")
    public String provideUsed(@Named("s") String s, @Named("i") int i) {
      return s + ":" + i;
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Provides
    @Singleton
    @Named("singletonProvides")
    public String provideSingleton(@Named("s") String s) {
      return "singletonProvides:" + s;
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Provides
    @Named("unusedProvides")
    public String provideUnused(@Named("s") String s) {
      return "unused:" + s;
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Provides
    @Named("failingProvides")
    public String provideFailing() throws IOException {
      throw new IOException("provider-checked");
    }

    @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
    @Provides
    @Named("nullProvides")
    @Nullable
    public String provideNull() {
      return null;
    }
  }

  @Test
  public void fastClass_singleMember_excludesUnannotatedMethod() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Method singleUnannotated = SingleMemberHost.class.getMethod("unannotatedHelper", String.class);

    assertThat(ClassBuilding.canFastInvokeMethod(singleUnannotated)).isFalse();
    assertThat(BytecodeGen.fastMethod(singleUnannotated)).isNull();
  }

  @Test
  public void fastClass_singleMember_generatesZeroFieldFastInvokerWithoutIntFunction()
      throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Constructor<SingleMemberHost> singleCtor = SingleMemberHost.class.getConstructor(String.class);

    Function<String, BiFunction<Object, Object[], Object>> singleTable =
        ClassBuilding.buildFastClass(SingleMemberHost.class);
    BiFunction<Object, Object[], Object> singleInvoker =
        singleTable.apply(ClassBuilding.signature(singleCtor));

    assertThat(singleInvoker).isNotNull();
    assertThat(singleInvoker).isInstanceOf(FastInvoker.class);
    assertThat(singleInvoker).isNotInstanceOf(IntFunction.class);
    assertThat(singleInvoker.getClass().getDeclaredFields()).isEmpty();
    assertThat(singleTable.apply("nonexistent;java.lang.String")).isNull();
  }

  @Test
  public void fastClass_singleMember_invokesViaApplyAndDirectInvoke1() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Constructor<SingleMemberHost> singleCtor = SingleMemberHost.class.getConstructor(String.class);
    BiFunction<Object, Object[], Object> singleInvoker =
        ClassBuilding.buildFastClass(SingleMemberHost.class)
            .apply(ClassBuilding.signature(singleCtor));

    SingleMemberHost fromApply = (SingleMemberHost) singleInvoker.apply(null, new Object[] {"a"});
    SingleMemberHost fromDirect =
        (SingleMemberHost) ((FastInvoker) singleInvoker).invoke1(null, "b");

    assertThat(fromApply.value).isEqualTo("a");
    assertThat(fromDirect.value).isEqualTo("b");
  }

  @Test
  public void fastClass_multiMember_excludesUnannotatedMethod() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Method multiUnannotated = MultiMemberHost.class.getMethod("unannotatedHelper", String.class);

    assertThat(ClassBuilding.canFastInvokeMethod(multiUnannotated)).isFalse();
    assertThat(BytecodeGen.fastMethod(multiUnannotated)).isNull();
  }

  @Test
  public void fastClass_multiMember_generatesIntFunctionWithOnlyIndexField() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Constructor<MultiMemberHost> multiCtor = MultiMemberHost.class.getConstructor(String.class);
    Method injectMethod = MultiMemberHost.class.getMethod("injectMethod", int.class);
    Method staticMethod = MultiMemberHost.class.getMethod("provideStatic", int.class);

    assertThat(ClassBuilding.canFastInvokeMethod(injectMethod)).isTrue();
    assertThat(ClassBuilding.canFastInvokeMethod(staticMethod)).isTrue();

    BiFunction<Object, Object[], Object> multiCtorInvoker = BytecodeGen.fastConstructor(multiCtor);
    assertThat(multiCtorInvoker).isInstanceOf(FastInvoker.class);
    assertThat(multiCtorInvoker).isInstanceOf(IntFunction.class);
    assertThat(multiCtorInvoker.getClass().getDeclaredFields()).hasLength(1);
    assertThat(multiCtorInvoker.getClass().getDeclaredFields()[0].getName()).isEqualTo("index");
  }

  @Test
  public void fastClass_multiMember_invokesConstructorInstanceAndStaticMethods() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    BiFunction<Object, Object[], Object> multiCtorInvoker =
        BytecodeGen.fastConstructor(MultiMemberHost.class.getConstructor(String.class));
    BiFunction<Object, Object[], Object> multiMethodInvoker =
        BytecodeGen.fastMethod(MultiMemberHost.class.getMethod("injectMethod", int.class));
    BiFunction<Object, Object[], Object> multiStaticInvoker =
        BytecodeGen.fastMethod(MultiMemberHost.class.getMethod("provideStatic", int.class));

    MultiMemberHost host =
        (MultiMemberHost) ((FastInvoker) multiCtorInvoker).invoke1(null, "hello");
    assertThat(host.ctorValue).isEqualTo("hello");
    assertThat(((FastInvoker) multiMethodInvoker).invoke1(host, 7)).isNull();
    assertThat(host.methodValue).isEqualTo("m:7");
    assertThat(((FastInvoker) multiStaticInvoker).invoke1(null, 41)).isEqualTo(42);
    assertThat(multiStaticInvoker.apply(null, new Object[] {99})).isEqualTo(100);
  }

  @Test
  public void fastClass_privateOnlyHost_returnsNull() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Function<String, BiFunction<Object, Object[], Object>> emptyTable =
        ClassBuilding.buildFastClass(PrivateOnlyHost.class);

    assertThat(emptyTable.apply("<init>")).isNull();
  }

  @Test
  public void fastClass_bridgeMethod_isExcludedWhileRealMethodWorks() throws Throwable {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    Method realTransform = AnnotatedBridgeSub.class.getDeclaredMethod("transform", String.class);
    Method bridgeTransform = AnnotatedBridgeSub.class.getDeclaredMethod("transform", Object.class);

    assertThat(bridgeTransform.isBridge()).isTrue();
    assertThat(ClassBuilding.canFastInvokeMethod(bridgeTransform)).isFalse();
    assertThat(BytecodeGen.fastMethod(bridgeTransform)).isNull();
    assertThat(ClassBuilding.canFastInvokeMethod(realTransform)).isTrue();
    BiFunction<Object, Object[], Object> transformInvoker = BytecodeGen.fastMethod(realTransform);
    assertThat(transformInvoker).isNotNull();
    assertThat(((FastInvoker) transformInvoker).invoke1(new AnnotatedBridgeSub(), "ok"))
        .isEqualTo("t:ok");
  }

  @Test
  public void toInstance_injectsFieldMethodAndVarargsMembers() {
    ToInstanceTarget toInstanceTarget = new ToInstanceTarget();
    Guice.createInjector(
        new LazyProvidesModule(),
        binder -> binder.bind(ToInstanceTarget.class).toInstance(toInstanceTarget));

    assertThat(toInstanceTarget.fieldValue).isEqualTo("hi");
    assertThat(toInstanceTarget.methodValue).isEqualTo("toInstance:42");
    assertThat(toInstanceTarget.varargsValue).isEqualTo("[a, b]");
  }

  @Test
  public void lazyFastClass_beforeFirstUse_allLazyFieldsAreNull() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(UnusedLazyService.class);
              binder.bind(UnscopedLazyService.class);
              binder.bind(UnscopedLazyMethodService.class);
            });

    assertThat(getLazyFastConstructorField(injector, UnusedLazyService.class)).isNull();
    assertThat(getLazyFastConstructorField(injector, UnscopedLazyService.class)).isNull();
    assertThat(getLazyMethodInvokerField(injector, UnscopedLazyMethodService.class)).isNull();
    assertThat(
            getLazyFastMethodField(injector, Key.get(String.class, Names.named("unusedProvides"))))
        .isNull();
    assertThat(getLazyFastMethodField(injector, Key.get(String.class, Names.named("usedProvides"))))
        .isNull();
    assertThat(
            getLazyFastMethodField(
                injector, Key.get(String.class, Names.named("singletonProvides"))))
        .isNull();
  }

  @Test
  public void singleUseSingleton_directCtorBinding_providesAndCachesInstance() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(), binder -> binder.bind(SingleUseCtorService.class));

    SingleUseCtorService singleUse = injector.getInstance(SingleUseCtorService.class);

    assertThat(singleUse.ctorArg).isEqualTo("hi");
    assertThat(injector.getInstance(SingleUseCtorService.class)).isSameInstanceAs(singleUse);
  }

  @Test
  public void singleUseSingleton_directMemberBinding_providesAndCachesInstance() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(), binder -> binder.bind(SingleUseService.class));

    SingleUseService singleUse = injector.getInstance(SingleUseService.class);

    assertThat(singleUse.fieldValue).isEqualTo("hi");
    assertThat(singleUse.methodValue).isEqualTo("method:42");
    assertThat(injector.getInstance(SingleUseService.class)).isSameInstanceAs(singleUse);
  }

  @Test
  public void singleUseSingleton_linkedBinding_providesAndCachesInstance() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder ->
                binder.bind(ServiceIface.class).to(LinkedSingletonImpl.class).in(Singleton.class));

    ServiceIface linked = injector.getInstance(ServiceIface.class);

    assertThat(linked.summary()).isEqualTo("linked:hi");
    assertThat(injector.getInstance(ServiceIface.class)).isSameInstanceAs(linked);
  }

  @Test
  public void singleUseSingleton_exposedPrivateBinding_providesAndCachesInstance() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            new PrivateModule() {
              @Override
              protected void configure() {
                bind(ExposedIface.class).to(ExposedSingletonImpl.class).in(Singleton.class);
                expose(ExposedIface.class);
              }
            });

    ExposedIface exposed = injector.getInstance(ExposedIface.class);

    assertThat(exposed.exposedSummary()).isEqualTo("exposed:hi");
    assertThat(injector.getInstance(ExposedIface.class)).isSameInstanceAs(exposed);
  }

  @Test
  public void singleUseSingleton_packagePrivateBinding_providesAndCachesInstance() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(), binder -> binder.bind(PackagePrivateSingleton.class));

    PackagePrivateSingleton pkg = injector.getInstance(PackagePrivateSingleton.class);

    assertThat(pkg.value).isEqualTo("hi");
    assertThat(injector.getInstance(PackagePrivateSingleton.class)).isSameInstanceAs(pkg);
  }

  @Test
  public void singleUseSingleton_packagePrivateMethodBinding_providesAndCachesInstance() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(), binder -> binder.bind(PackagePrivateMethodSingleton.class));

    PackagePrivateMethodSingleton pkg = injector.getInstance(PackagePrivateMethodSingleton.class);

    assertThat(pkg.methodValue).isEqualTo("pkg:42");
    assertThat(injector.getInstance(PackagePrivateMethodSingleton.class)).isSameInstanceAs(pkg);
  }

  @Test
  public void singleUseSingleton_andToInstance_skipFastClassAndFieldWarmup() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    ToInstanceTarget toInstanceTarget = new ToInstanceTarget();
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(SingleUseCtorService.class);
              binder.bind(SingleUseService.class);
              binder.bind(ServiceIface.class).to(LinkedSingletonImpl.class).in(Singleton.class);
              binder.bind(ToInstanceTarget.class).toInstance(toInstanceTarget);
            });

    injector.getInstance(SingleUseCtorService.class);
    injector.getInstance(SingleUseService.class);
    injector.getInstance(ServiceIface.class);

    assertThat(getLazyFastConstructorField(injector, SingleUseCtorService.class)).isNull();
    assertThat(getLazyFastConstructorField(injector, LinkedSingletonImpl.class)).isNull();
    assertThat(getLazyMethodInvokerField(injector, SingleUseService.class)).isNull();
    assertThat(getFieldFastState(injector, SingleUseService.class)).isNull();
    assertThat(getLazyMethodInvokerField(injector, ToInstanceTarget.class)).isNull();
    assertThat(getFieldFastState(injector, ToInstanceTarget.class)).isNull();
  }

  @Test
  public void unscopedService_firstProvision_returnsFreshInstancesWithInjectedMembers() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(UnscopedLazyService.class);
              binder.bind(UnscopedLazyMethodService.class);
            });

    UnscopedLazyService u1 = injector.getInstance(UnscopedLazyService.class);
    UnscopedLazyService u2 = injector.getInstance(UnscopedLazyService.class);
    UnscopedLazyMethodService m1 = injector.getInstance(UnscopedLazyMethodService.class);
    UnscopedLazyMethodService m2 = injector.getInstance(UnscopedLazyMethodService.class);

    assertThat(u1).isNotSameInstanceAs(u2);
    assertThat(u1.value).isEqualTo("hi");
    assertThat(m1).isNotSameInstanceAs(m2);
    assertThat(m1.methodValue).isEqualTo("unscoped:42");
  }

  @Test
  public void unscopedService_firstProvision_populatesLazyFastClassFields() throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(UnscopedLazyService.class);
              binder.bind(UnscopedLazyMethodService.class);
            });

    injector.getInstance(UnscopedLazyService.class);
    injector.getInstance(UnscopedLazyMethodService.class);

    assertThat(getLazyFastConstructorField(injector, UnscopedLazyService.class)).isNotNull();
    assertThat(getLazyMethodInvokerField(injector, UnscopedLazyMethodService.class)).isNotNull();
  }

  @Test
  public void providesMethods_unscopedAndSingleton_returnExpectedValues() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(Key.get(String.class, Names.named("usedProvides"))))
        .isEqualTo("hi:42");
    assertThat(injector.getInstance(Key.get(String.class, Names.named("singletonProvides"))))
        .isEqualTo("singletonProvides:hi");
  }

  @Test
  public void providesMethod_firstProvision_populatesLazyFastClassOnlyForInvokedBindings()
      throws Exception {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    assumeFalse(InternalFlags.getUseMethodHandlesOption());
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(), binder -> binder.bind(UnusedLazyService.class));

    injector.getInstance(Key.get(String.class, Names.named("usedProvides")));
    injector.getInstance(Key.get(String.class, Names.named("singletonProvides")));

    assertThat(getLazyFastMethodField(injector, Key.get(String.class, Names.named("usedProvides"))))
        .isNotNull();
    assertThat(
            getLazyFastMethodField(
                injector, Key.get(String.class, Names.named("singletonProvides"))))
        .isNotNull();
    assertThat(getLazyFastConstructorField(injector, UnusedLazyService.class)).isNull();
    assertThat(
            getLazyFastMethodField(injector, Key.get(String.class, Names.named("unusedProvides"))))
        .isNull();
  }

  @Test
  public void singleUseConstructor_arity0_cachesSingleton() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S0.class)).isSameInstanceAs(injector.getInstance(S0.class));
  }

  @Test
  public void singleUseConstructor_arity1_injectsParameter() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S1.class).a).isEqualTo("hi");
  }

  @Test
  public void singleUseConstructor_arity2_injectsParameters() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S2.class).sum).isEqualTo("hi:42");
  }

  @Test
  public void singleUseConstructor_arity3_injectsParameters() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S3.class).sum).isEqualTo("hi:42:99");
  }

  @Test
  public void singleUseConstructor_arity4_injectsParameters() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S4.class).sum).isEqualTo("hi:42:99:2.5");
  }

  @Test
  public void singleUseConstructor_arity5_injectsParameters() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S5.class).sum).isEqualTo("hi:42:99:2.5:true");
  }

  @Test
  public void singleUseConstructor_arity6_injectsParameters() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S6.class).sum).isEqualTo("hi:42:99:2.5:true:OBJ");
  }

  @Test
  public void singleUseConstructor_arity7_injectsParameters() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    assertThat(injector.getInstance(S7.class).sum).isEqualTo("hi:42:99:2.5:true:OBJ:Z");
  }

  @Test
  public void singleUseConstructor_varargs_injectsArray() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    VarargsSingleton v1 = injector.getInstance(VarargsSingleton.class);

    assertThat(v1.items).asList().containsExactly("a", "b").inOrder();
  }

  @Test
  public void singleUseConstructor_multiArgVarargs_injectsHeadAndVarargs() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    MultiArgVarargsSingleton v2 = injector.getInstance(MultiArgVarargsSingleton.class);

    assertThat(v2.count).isEqualTo(42);
    assertThat(v2.items).asList().containsExactly("a", "b").inOrder();
  }

  @Test
  public void singleUseConstructor_nullableVarargs_injectsNull() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    NullableVarargsSingleton v3 = injector.getInstance(NullableVarargsSingleton.class);

    assertThat(v3.items).isNull();
  }

  @Test
  public void constructionProxy_nullArgsArraySingleUse_constructsInstance() throws Exception {
    ConstructionProxy<S0> s0Proxy =
        new DefaultConstructionProxyFactory<S0>(InjectionPoint.forConstructorOf(S0.class)).create();

    assertThat(s0Proxy.newInstanceSingleUse((Object[]) null)).isInstanceOf(S0.class);
  }

  @Test
  public void constructionProxy_nullArgsArray_constructsInstance() throws Exception {
    ConstructionProxy<S0> s0Proxy =
        new DefaultConstructionProxyFactory<S0>(InjectionPoint.forConstructorOf(S0.class)).create();

    assertThat(s0Proxy.newInstance((Object[]) null)).isInstanceOf(S0.class);
  }

  @Test
  public void constructionProxy_varargsNewInstanceSingleUse_passesArrayDirectly() throws Exception {
    ConstructionProxy<VarargsSingleton> proxy =
        new DefaultConstructionProxyFactory<VarargsSingleton>(
                InjectionPoint.forConstructorOf(VarargsSingleton.class))
            .create();

    VarargsSingleton instance = proxy.newInstanceSingleUse((Object) new String[] {"a", "b"});

    assertThat(instance.items).asList().containsExactly("a", "b").inOrder();
  }

  @Test
  public void singleUseConstructor_exceedsMaxMethodHandleParamSlots_fallsBackWithoutThrowing() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> binder.bind(WideSlotsSingleUseTarget.class).in(Singleton.class));

    WideSlotsSingleUseTarget target = injector.getInstance(WideSlotsSingleUseTarget.class);

    assertThat(target.sum).isEqualTo(126 * 99L + 42L);
  }

  @Test
  public void methodHandleMembersInjector_singleUseWithoutListeners_skipsNotifyListenersHandle()
      throws Exception {
    assumeTrue(InternalFlags.getUseMethodHandlesOption());
    Injector injector = Guice.createInjector(Stage.PRODUCTION, new LazyProvidesModule());
    ToInstanceTarget target = new ToInstanceTarget();
    MembersInjectorImpl<ToInstanceTarget> mi =
        (MembersInjectorImpl<ToInstanceTarget>) injector.getMembersInjector(ToInstanceTarget.class);

    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      mi.injectMembers(target, ctx, /* singleUse= */ true);
    }

    assertThat(target.fieldValue).isEqualTo("hi");
    assertThat(getNotifyListenersHandle(injector, ToInstanceTarget.class)).isNull();
  }

  @Test
  public void
      methodHandleMembersInjector_singleUseWithListener_skipsNotifyListenersHandleAndNotifies()
          throws Exception {
    assumeTrue(InternalFlags.getUseMethodHandlesOption());
    AtomicInteger listenerHits = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new LazyProvidesModule(),
            binder ->
                binder.bindListener(
                    Matchers.only(TypeLiteral.get(ToInstanceTarget.class)),
                    new TypeListener() {
                      @Override
                      public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                        encounter.register(
                            (InjectionListener<I>) instance -> listenerHits.incrementAndGet());
                      }
                    }));
    ToInstanceTarget target = new ToInstanceTarget();
    MembersInjectorImpl<ToInstanceTarget> mi =
        (MembersInjectorImpl<ToInstanceTarget>) injector.getMembersInjector(ToInstanceTarget.class);

    try (InternalContext ctx = ((InjectorImpl) injector).enterContext()) {
      mi.injectMembers(target, ctx, /* singleUse= */ true);
    }

    assertThat(target.fieldValue).isEqualTo("hi");
    assertThat(listenerHits.get()).isEqualTo(1);
    assertThat(getNotifyListenersHandle(injector, ToInstanceTarget.class)).isNull();
  }

  @Test
  public void methodHandleMembersInjector_toInstanceWithListener_skipsNotifyListenersHandle()
      throws Exception {
    assumeTrue(InternalFlags.getUseMethodHandlesOption());
    AtomicInteger listenerHits = new AtomicInteger();
    ToInstanceTarget target = new ToInstanceTarget();
    Injector injector =
        Guice.createInjector(
            Stage.PRODUCTION,
            new LazyProvidesModule(),
            binder -> {
              binder.bind(ToInstanceTarget.class).toInstance(target);
              binder.bindListener(
                  Matchers.only(TypeLiteral.get(ToInstanceTarget.class)),
                  new TypeListener() {
                    @Override
                    public <I> void hear(TypeLiteral<I> type, TypeEncounter<I> encounter) {
                      encounter.register(
                          (InjectionListener<I>) instance -> listenerHits.incrementAndGet());
                    }
                  });
            });

    assertThat(target.fieldValue).isEqualTo("hi");
    assertThat(listenerHits.get()).isEqualTo(1);
    assertThat(getNotifyListenersHandle(injector, ToInstanceTarget.class)).isNull();
  }

  @Test
  public void singleFieldInjector_injectSingleUse_skipsWarmupWhileTriggeringUnscopedDepFastClass()
      throws Exception {
    Injector injector = Guice.createInjector(Stage.PRODUCTION, new LazyProvidesModule());

    SingleUseFieldHost host = injector.getInstance(SingleUseFieldHost.class);

    assertThat(host.dep).isNotNull();
    assertThat(getFieldFastState(injector, SingleUseFieldHost.class)).isNull();
    if (!InternalFlags.getUseMethodHandlesOption() && InternalFlags.isBytecodeGenEnabled()) {
      assertThat(getLazyFastConstructorField(injector, UnscopedFieldDep.class)).isNotNull();
    }
  }

  @Test
  public void singleUseConstructor_runtimeException_wrapsWithErrorInjectingConstructor() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> binder.bind(ThrowingCtorRuntime.class).in(Singleton.class));

    ProvisionException rtEx =
        assertThrows(
            ProvisionException.class, () -> injector.getInstance(ThrowingCtorRuntime.class));

    assertThat(rtEx).hasCauseThat().isInstanceOf(IllegalStateException.class);
    assertThat(rtEx).hasCauseThat().hasMessageThat().isEqualTo("ctor-runtime");
    assertThat(rtEx).hasMessageThat().contains("[Guice/ErrorInjectingConstructor]");
  }

  @Test
  public void singleUseConstructor_checkedException_wrapsWithErrorInjectingConstructor() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> binder.bind(ThrowingCtorChecked.class).in(Singleton.class));

    ProvisionException checkedEx =
        assertThrows(
            ProvisionException.class, () -> injector.getInstance(ThrowingCtorChecked.class));

    assertThat(checkedEx).hasCauseThat().isInstanceOf(IOException.class);
    assertThat(checkedEx).hasCauseThat().hasMessageThat().isEqualTo("ctor-checked");
    assertThat(checkedEx).hasMessageThat().contains("[Guice/ErrorInjectingConstructor]");
  }

  @Test
  public void singleUseConstructor_error_wrapsWithErrorInjectingConstructor() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> binder.bind(ThrowingCtorError.class).in(Singleton.class));

    ProvisionException errEx =
        assertThrows(ProvisionException.class, () -> injector.getInstance(ThrowingCtorError.class));

    assertThat(errEx).hasCauseThat().isInstanceOf(AssertionError.class);
    assertThat(errEx).hasCauseThat().hasMessageThat().isEqualTo("ctor-error");
    assertThat(errEx).hasMessageThat().contains("[Guice/ErrorInjectingConstructor]");
  }

  @Test
  public void singleUseMethod_checkedException_wrapsWithErrorInjectingMethod() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> binder.bind(ThrowingMethodHost.class).in(Singleton.class));

    ProvisionException methodEx =
        assertThrows(
            ProvisionException.class, () -> injector.getInstance(ThrowingMethodHost.class));

    assertThat(methodEx).hasCauseThat().isInstanceOf(IOException.class);
    assertThat(methodEx).hasMessageThat().contains("[Guice/ErrorInjectingMethod]");
  }

  @Test
  public void singleUseParameterFailure_propagatesWithoutErrorInjectingConstructor() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(FailingParamHost.class).in(Singleton.class);
              binder
                  .bind(String.class)
                  .annotatedWith(Names.named("failingParam"))
                  .toProvider(() -> {
                    throw new IllegalArgumentException("param-boom");
                  });
            });

    ProvisionException paramEx =
        assertThrows(ProvisionException.class, () -> injector.getInstance(FailingParamHost.class));

    assertThat(paramEx).hasCauseThat().isInstanceOf(IllegalArgumentException.class);
    assertThat(paramEx).hasMessageThat().doesNotContain("[Guice/ErrorInjectingConstructor]");
  }

  @Test
  public void lazyProvidesMethod_checkedException_wrapsInProvisionException() {
    Injector injector = Guice.createInjector(new LazyProvidesModule());

    Key<String> failingKey = Key.get(String.class, Names.named("failingProvides"));
    ProvisionException provEx =
        assertThrows(ProvisionException.class, () -> injector.getInstance(failingKey));

    assertThat(provEx).hasCauseThat().isInstanceOf(IOException.class);
    assertThat(provEx).hasCauseThat().hasMessageThat().isEqualTo("provider-checked");
  }

  @Test
  public void singleUseCircularSingleton_resolvesProxyCycle() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(CycleA.class).to(CycleAImpl.class);
              binder.bind(CycleB.class).to(CycleBImpl.class);
            });

    CycleA a = injector.getInstance(CycleA.class);
    CycleB b = injector.getInstance(CycleB.class);

    assertThat(a.getB()).isSameInstanceAs(b);
    assertThat(b.getA()).isNotNull();
  }

  @Test
  public void singleUseSingleton_provisionListener_firesOnProvision() throws Exception {
    AtomicInteger listenerCalls = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(SingleUseCtorService.class);
              binder.bindListener(
                  Matchers.any(),
                  new ProvisionListener() {
                    @Override
                    public <T> void onProvision(ProvisionInvocation<T> provision) {
                      if (provision.getBinding().getKey().getTypeLiteral().getRawType()
                          == SingleUseCtorService.class) {
                        listenerCalls.incrementAndGet();
                      }
                      provision.provision();
                    }
                  });
            });

    assertThat(injector.getInstance(SingleUseCtorService.class).ctorArg).isEqualTo("hi");
    assertThat(listenerCalls.get()).isEqualTo(1);
    if (InternalFlags.isBytecodeGenEnabled() && !InternalFlags.getUseMethodHandlesOption()) {
      assertThat(getLazyFastConstructorField(injector, SingleUseCtorService.class)).isNull();
    }
  }

  public interface ExposedUnscopedIface {
    String exposedValue();
  }

  @SuppressWarnings("UnnecessarilyVisible") // Public so CHILD classloading exercises FastClass.
  public static class ExposedUnscopedImpl implements ExposedUnscopedIface {
    private final String value;

    @Inject
    public ExposedUnscopedImpl(@Named("s") String value) {
      this.value = value;
    }

    @Override
    public String exposedValue() {
      return value;
    }
  }

  @Test
  public void singleUseSingleton_parentLinkedToUnscopedExposedPrivateBinding_skipsFastClass()
      throws Exception {
    Key<ExposedUnscopedIface> parentSingletonKey =
        Key.get(ExposedUnscopedIface.class, Names.named("parentSingletonExposed"));
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            new PrivateModule() {
              @Override
              protected void configure() {
                bind(ExposedUnscopedIface.class).to(ExposedUnscopedImpl.class);
                expose(ExposedUnscopedIface.class);
              }
            },
            binder ->
                binder.bind(parentSingletonKey).to(ExposedUnscopedIface.class).in(Singleton.class));

    ExposedUnscopedIface first = injector.getInstance(parentSingletonKey);

    assertThat(first.exposedValue()).isEqualTo("hi");
    assertThat(injector.getInstance(parentSingletonKey)).isSameInstanceAs(first);
    if (InternalFlags.isBytecodeGenEnabled() && !InternalFlags.getUseMethodHandlesOption()) {
      ExposedBinding<?> exposedBinding =
          (ExposedBinding<?>) injector.getBinding(ExposedUnscopedIface.class);
      Injector privateInjector = exposedBinding.getPrivateElements().getInjector();
      assertThat(getLazyFastConstructorField(privateInjector, ExposedUnscopedImpl.class)).isNull();
    }
  }

  static final class NullableProvidesConsumer {
    @Nullable final String value;

    @Inject
    NullableProvidesConsumer(@Named("nullProvides") @Nullable String value) {
      this.value = value;
    }
  }

  @Test
  public void fastClassProviderMethod_nullableProvides_returnsNull() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(), binder -> binder.bind(NullableProvidesConsumer.class));

    NullableProvidesConsumer consumer = injector.getInstance(NullableProvidesConsumer.class);

    assertThat(consumer.value).isNull();
  }

  static final class ToInstanceStaticVarargsModule extends AbstractModule {
    @Provides
    @Named("toInstanceArr")
    String[] provideArray() {
      return new String[] {"x", "y"};
    }

    @Provides
    @Named("toInstanceStaticVarargs")
    static String provideStaticVarargs(@Named("toInstanceArr") String... items) {
      return String.join(",", items);
    }
  }

  static final class ToInstanceStaticVarargsTarget {
    @Inject
    @Named("toInstanceStaticVarargs")
    String value;
  }

  @Test
  public void toInstance_injectingStaticVarargsProvides_succeeds() {
    ToInstanceStaticVarargsTarget target = new ToInstanceStaticVarargsTarget();
    Injector unused =
        Guice.createInjector(
            new ToInstanceStaticVarargsModule(),
            binder -> binder.bind(ToInstanceStaticVarargsTarget.class).toInstance(target));

    assertThat(target.value).isEqualTo("x,y");
  }

  public static final class SkipFastClassProvidesSource {
    // Public and outside Module intentionally to observe ProviderMethodsModule.forObject(...) skip.
    @SuppressWarnings({"ProvidesMethodOutsideOfModule", "UnnecessarilyVisible"})
    @Provides
    @Named("noFastClass")
    public String provideValue() {
      return "reflective";
    }
  }

  @Test
  public void providerMethodsModule_forObject_skipsFastClassProviderMethod() {
    Key<String> key = Key.get(String.class, Names.named("noFastClass"));
    Injector injector =
        Guice.createInjector(ProviderMethodsModule.forObject(new SkipFastClassProvidesSource()));

    assertThat(injector.getInstance(key)).isEqualTo("reflective");
    if (!InternalFlags.getUseMethodHandlesOption()) {
      InternalProviderInstanceBindingImpl<?> providerBinding =
          (InternalProviderInstanceBindingImpl<?>) injector.getBinding(key);
      assertThat(providerBinding.getUserSuppliedProvider().getClass().getSimpleName())
          .isEqualTo("ReflectionProviderMethod");
    }
  }

  @Test
  public void singleUseSingleton_aopInterceptor_wrapsConstructedInstance() {
    assumeTrue(InternalFlags.isBytecodeGenEnabled());
    AtomicInteger aopCalls = new AtomicInteger();
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.bind(AopInterceptedSingleton.class);
              binder.bindInterceptor(
                  Matchers.subclassesOf(AopInterceptedSingleton.class),
                  Matchers.any(),
                  (MethodInterceptor)
                      invocation -> {
                        aopCalls.incrementAndGet();
                        return "intercepted:" + invocation.proceed();
                      });
            });

    AopInterceptedSingleton aop = injector.getInstance(AopInterceptedSingleton.class);

    assertThat(aop.ping()).isEqualTo("intercepted:real");
    assertThat(aopCalls.get()).isEqualTo(1);
  }

  @Test
  public void requireExplicitBindings_linkedSingletonSingleUse_succeeds() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.requireExplicitBindings();
              binder.bind(ServiceIface.class).to(LinkedSingletonImpl.class).in(Singleton.class);
            });

    assertThat(injector.getInstance(ServiceIface.class).summary()).isEqualTo("linked:hi");
  }

  @Test
  public void requireExplicitBindings_unlinkedSingletonTarget_throwsConfigurationException() {
    Injector injector =
        Guice.createInjector(
            new LazyProvidesModule(),
            binder -> {
              binder.requireExplicitBindings();
              binder.bind(ServiceIface.class).to(LinkedSingletonImpl.class).in(Singleton.class);
            });

    assertThrows(
        ConfigurationException.class, () -> injector.getInstance(LinkedSingletonImpl.class));
  }

  @Test
  public void lazyFastClassAndSingleUse_concurrentResolution_succeeds() throws Exception {
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int iter = 0; iter < 10; iter++) {
        Injector injector =
            Guice.createInjector(
                new LazyProvidesModule(),
                new AbstractModule() {
                  @Override
                  protected void configure() {
                    bind(SingleUseCtorService.class);
                    bind(SingleUseService.class);
                    bind(UnscopedLazyService.class);
                    bind(UnscopedLazyMethodService.class);
                  }
                });
        Provider<SingleUseCtorService> ctorProvider =
            injector.getProvider(SingleUseCtorService.class);
        Provider<SingleUseService> singletonProvider = injector.getProvider(SingleUseService.class);
        Provider<UnscopedLazyService> unscopedProvider =
            injector.getProvider(UnscopedLazyService.class);
        Provider<UnscopedLazyMethodService> unscopedMethodProvider =
            injector.getProvider(UnscopedLazyMethodService.class);
        Provider<String> providesProvider =
            injector.getProvider(Key.get(String.class, Names.named("usedProvides")));

        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<SingleUseService>> futures = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
          futures.add(
              pool.submit(
                  (Callable<SingleUseService>)
                      () -> {
                        barrier.await();
                        assertThat(ctorProvider.get().ctorArg).isEqualTo("hi");
                        SingleUseService s = singletonProvider.get();
                        assertThat(s.fieldValue).isEqualTo("hi");
                        assertThat(s.methodValue).isEqualTo("method:42");

                        assertThat(unscopedProvider.get().value).isEqualTo("hi");
                        assertThat(unscopedMethodProvider.get().methodValue)
                            .isEqualTo("unscoped:42");

                        assertThat(providesProvider.get()).isEqualTo("hi:42");
                        return s;
                      }));
        }
        SingleUseService first = futures.get(0).get();
        for (int t = 1; t < threads; t++) {
          assertThat(futures.get(t).get()).isSameInstanceAs(first);
        }
      }
    } finally {
      pool.shutdownNow();
    }
  }

  // --- Reflection helpers to assert lazy FastClass & field warmup fields ---

  @Nullable
  private static Object getLazyFastConstructorField(Injector injector, Class<?> type)
      throws Exception {
    Binding<?> binding = injector.getBinding(type);
    ConstructorBindingImpl<?> ctorBinding = (ConstructorBindingImpl<?>) binding;
    Field factoryField = ConstructorBindingImpl.class.getDeclaredField("factory");
    factoryField.setAccessible(true);
    Object factory = factoryField.get(ctorBinding);
    Field ciField = factory.getClass().getDeclaredField("constructorInjector");
    ciField.setAccessible(true);
    ConstructorInjector<?> ci = (ConstructorInjector<?>) ciField.get(factory);
    ConstructionProxy<?> proxy = ci.getConstructionProxy();
    Field fastCtorField = proxy.getClass().getDeclaredField("fastConstructor");
    fastCtorField.setAccessible(true);
    return fastCtorField.get(proxy);
  }

  @Nullable
  private static Object getLazyMethodInvokerField(Injector injector, Class<?> type)
      throws Exception {
    MembersInjectorImpl<?> mi = (MembersInjectorImpl<?>) injector.getMembersInjector(type);
    for (SingleMemberInjector smi : mi.getMemberInjectors()) {
      if (smi instanceof SingleMethodInjector) {
        Field invokerField = SingleMethodInjector.class.getDeclaredField("methodInvoker");
        invokerField.setAccessible(true);
        Object invoker = invokerField.get(smi);
        Field fastMethodField = invoker.getClass().getDeclaredField("fastMethod");
        fastMethodField.setAccessible(true);
        return fastMethodField.get(invoker);
      }
    }
    throw new AssertionError("No SingleMethodInjector found on " + type);
  }

  @Nullable
  private static Object getFieldFastState(Injector injector, Class<?> type) throws Exception {
    MembersInjectorImpl<?> mi = (MembersInjectorImpl<?>) injector.getMembersInjector(type);
    for (SingleMemberInjector smi : mi.getMemberInjectors()) {
      if (smi instanceof SingleFieldInjector) {
        Field stateField = SingleFieldInjector.class.getDeclaredField("fastState");
        stateField.setAccessible(true);
        return stateField.get(smi);
      }
    }
    throw new AssertionError("No SingleFieldInjector found on " + type);
  }

  @Nullable
  private static Object getNotifyListenersHandle(Injector injector, Class<?> type)
      throws Exception {
    MembersInjector<?> mi = injector.getMembersInjector(type);
    Field handleField = mi.getClass().getDeclaredField("notifyListenersHandle");
    handleField.setAccessible(true);
    return handleField.get(mi);
  }

  @Nullable
  private static Object getLazyFastMethodField(Injector injector, Key<?> key) throws Exception {
    Binding<?> binding = injector.getBinding(key);
    InternalProviderInstanceBindingImpl<?> providerBinding =
        (InternalProviderInstanceBindingImpl<?>) binding;
    Object provider = providerBinding.getUserSuppliedProvider();
    Field fastMethodField = provider.getClass().getDeclaredField("fastMethod");
    fastMethodField.setAccessible(true);
    return fastMethodField.get(provider);
  }
}
