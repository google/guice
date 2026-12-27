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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;

import com.google.inject.TypeLiteral;
import com.google.inject.spi.InjectionPoint;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.TypeReference;

/**
 * Tests {@link InjectionPoint} bytecode edge cases for fresh reflection copies, including
 * return-type disambiguation when methods share a name and erased parameter types and {@link
 * LinkageError} fallback when unrelated non-public members reference absent optional types.
 */
@RunWith(JUnit4.class)
public final class InjectionPointReturnTypeCollisionTest {

  public static final class TypeUse {
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE_USE)
    public @interface Nullable {}

    private TypeUse() {}
  }

  @Test
  public void genericMethodsSameErasedParametersDistinctReturnTypes_preservesPerMethodNullability()
      throws Exception {
    Class<?> targetClass = defineGenericReturnOverloadTarget();
    Method nullableMethod = null;
    Method nonNullMethod = null;
    for (Method m : targetClass.getDeclaredMethods()) {
      if (m.getName().equals("compute")) {
        if (m.getReturnType() == Object.class) {
          nullableMethod = m;
        } else if (m.getReturnType() == String.class) {
          nonNullMethod = m;
        }
      }
    }
    assertNotNull(nullableMethod);
    assertNotNull(nonNullMethod);

    InjectionPoint nullablePoint =
        InjectionPoint.forMethod(nullableMethod, TypeLiteral.get(targetClass));
    InjectionPoint nonNullPoint =
        InjectionPoint.forMethod(nonNullMethod, TypeLiteral.get(targetClass));

    assertThat(nullablePoint.getDependencies()).hasSize(1);
    assertThat(nullablePoint.getDependencies().get(0).isNullable()).isTrue();
    assertThat(nonNullPoint.getDependencies()).hasSize(1);
    assertThat(nonNullPoint.getDependencies().get(0).isNullable()).isFalse();
  }

  @Test
  public void publicGenericMethod_unrelatedPrivateMethodMissingClass_fallsBackAndDetectsNullable()
      throws Exception {
    Class<?> targetClass = defineClassWithUnresolvablePrivateMember();
    Method publicMethod = targetClass.getMethod("inject", List.class, List.class);
    assertThrows(
        NoClassDefFoundError.class,
        () -> targetClass.getDeclaredMethod("inject", List.class, List.class));

    InjectionPoint point = InjectionPoint.forMethod(publicMethod, TypeLiteral.get(targetClass));

    assertThat(point.getDependencies()).hasSize(2);
    assertThat(point.getDependencies().get(0).isNullable()).isTrue();
    assertThat(point.getDependencies().get(1).isNullable()).isFalse();
  }

  @Test
  public void
      publicGenericConstructor_unrelatedPrivateConstructorMissingClass_fallsBackAndDetectsNullable()
          throws Exception {
    Class<?> targetClass = defineClassWithUnresolvablePrivateMember();
    Constructor<?> publicCtor = targetClass.getConstructor(List.class, List.class);
    assertThrows(
        NoClassDefFoundError.class,
        () -> targetClass.getDeclaredConstructor(List.class, List.class));

    InjectionPoint point = InjectionPoint.forConstructor(publicCtor);

    assertThat(point.getDependencies()).hasSize(2);
    assertThat(point.getDependencies().get(0).isNullable()).isTrue();
    assertThat(point.getDependencies().get(1).isNullable()).isFalse();
  }

  private static Class<?> defineClassWithUnresolvablePrivateMember() {
    String internalName = "com/google/inject/internal/AsmMissingOptionalDepTarget";
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        Opcodes.V11,
        Opcodes.ACC_PUBLIC,
        internalName,
        null,
        Type.getInternalName(Object.class),
        null);

    MethodVisitor ctorMv =
        cw.visitMethod(
            Opcodes.ACC_PUBLIC,
            "<init>",
            "(Ljava/util/List;Ljava/util/List;)V",
            "(Ljava/util/List<Ljava/lang/String;>;Ljava/util/List<Ljava/lang/String;>;)V",
            null);
    ctorMv
        .visitTypeAnnotation(
            TypeReference.newFormalParameterReference(0).getValue(),
            /* typePath= */ null,
            Type.getDescriptor(TypeUse.Nullable.class),
            /* visible= */ true)
        .visitEnd();
    ctorMv.visitCode();
    ctorMv.visitVarInsn(Opcodes.ALOAD, 0);
    ctorMv.visitMethodInsn(
        Opcodes.INVOKESPECIAL, Type.getInternalName(Object.class), "<init>", "()V", false);
    ctorMv.visitInsn(Opcodes.RETURN);
    ctorMv.visitMaxs(0, 0);
    ctorMv.visitEnd();

    MethodVisitor publicMv =
        cw.visitMethod(
            Opcodes.ACC_PUBLIC,
            "inject",
            "(Ljava/util/List;Ljava/util/List;)V",
            "(Ljava/util/List<Ljava/lang/String;>;Ljava/util/List<Ljava/lang/String;>;)V",
            null);
    publicMv
        .visitTypeAnnotation(
            TypeReference.newFormalParameterReference(0).getValue(),
            /* typePath= */ null,
            Type.getDescriptor(TypeUse.Nullable.class),
            /* visible= */ true)
        .visitEnd();
    publicMv.visitCode();
    publicMv.visitInsn(Opcodes.RETURN);
    publicMv.visitMaxs(0, 0);
    publicMv.visitEnd();

    // Private member referencing a missing optional type causes getDeclaredMethod/Constructor
    // to throw NoClassDefFoundError while public getMethod/getConstructor still succeed.
    MethodVisitor privateMv =
        cw.visitMethod(
            Opcodes.ACC_PRIVATE,
            "unusedOptional",
            "(Lcom/google/inject/internal/MissingOptionalType;)V",
            null,
            null);
    privateMv.visitCode();
    privateMv.visitInsn(Opcodes.RETURN);
    privateMv.visitMaxs(0, 0);
    privateMv.visitEnd();

    // Private constructor referencing a missing optional type triggers the same LinkageError
    // on getDeclaredConstructor.
    MethodVisitor privateCtorMv =
        cw.visitMethod(
            Opcodes.ACC_PRIVATE,
            "<init>",
            "(Lcom/google/inject/internal/MissingOptionalType;)V",
            null,
            null);
    privateCtorMv.visitCode();
    privateCtorMv.visitVarInsn(Opcodes.ALOAD, 0);
    privateCtorMv.visitMethodInsn(
        Opcodes.INVOKESPECIAL, Type.getInternalName(Object.class), "<init>", "()V", false);
    privateCtorMv.visitInsn(Opcodes.RETURN);
    privateCtorMv.visitMaxs(0, 0);
    privateCtorMv.visitEnd();

    cw.visitEnd();
    byte[] bytecode = cw.toByteArray();
    return new ClassLoader(InjectionPointReturnTypeCollisionTest.class.getClassLoader()) {
      Class<?> define() {
        return defineClass(internalName.replace('/', '.'), bytecode, 0, bytecode.length);
      }
    }.define();
  }

  private static Class<?> defineGenericReturnOverloadTarget() {
    String internalName = "com/google/inject/internal/AsmGenericReturnOverloadTarget";
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        Opcodes.V11,
        Opcodes.ACC_PUBLIC,
        internalName,
        null,
        Type.getInternalName(Object.class),
        null);

    MethodVisitor nullableMv =
        cw.visitMethod(
            Opcodes.ACC_PUBLIC,
            "compute",
            "(Ljava/util/List;)Ljava/lang/Object;",
            "(Ljava/util/List<Ljava/lang/String;>;)Ljava/lang/Object;",
            null);
    nullableMv
        .visitTypeAnnotation(
            TypeReference.newFormalParameterReference(0).getValue(),
            /* typePath= */ null,
            Type.getDescriptor(TypeUse.Nullable.class),
            /* visible= */ true)
        .visitEnd();
    nullableMv.visitCode();
    nullableMv.visitInsn(Opcodes.ACONST_NULL);
    nullableMv.visitInsn(Opcodes.ARETURN);
    nullableMv.visitMaxs(0, 0);
    nullableMv.visitEnd();

    MethodVisitor nonNullMv =
        cw.visitMethod(
            Opcodes.ACC_PUBLIC,
            "compute",
            "(Ljava/util/List;)Ljava/lang/String;",
            "(Ljava/util/List<Ljava/lang/String;>;)Ljava/lang/String;",
            null);
    nonNullMv.visitCode();
    nonNullMv.visitInsn(Opcodes.ACONST_NULL);
    nonNullMv.visitInsn(Opcodes.ARETURN);
    nonNullMv.visitMaxs(0, 0);
    nonNullMv.visitEnd();

    cw.visitEnd();
    byte[] bytecode = cw.toByteArray();
    return new ClassLoader(InjectionPointReturnTypeCollisionTest.class.getClassLoader()) {
      Class<?> define() {
        return defineClass(internalName.replace('/', '.'), bytecode, 0, bytecode.length);
      }
    }.define();
  }
}
