/*
 * Copyright (C) 2020 Google Inc.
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

import static com.google.inject.internal.BytecodeGen.FASTCLASS_BY_GUICE_MARKER;
import static com.google.inject.internal.aop.BytecodeTasks.box;
import static com.google.inject.internal.aop.BytecodeTasks.pushInteger;
import static com.google.inject.internal.aop.BytecodeTasks.unpackArguments;
import static com.google.inject.internal.aop.BytecodeTasks.unpackDirectArguments;
import static java.lang.reflect.Modifier.FINAL;
import static java.lang.reflect.Modifier.PRIVATE;
import static java.lang.reflect.Modifier.PUBLIC;
import static java.lang.reflect.Modifier.STATIC;
import static org.objectweb.asm.ClassWriter.COMPUTE_MAXS;
import static org.objectweb.asm.Opcodes.ACC_SUPER;
import static org.objectweb.asm.Opcodes.ACONST_NULL;
import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.ARETURN;
import static org.objectweb.asm.Opcodes.ASTORE;
import static org.objectweb.asm.Opcodes.CHECKCAST;
import static org.objectweb.asm.Opcodes.DUP;
import static org.objectweb.asm.Opcodes.F_SAME;
import static org.objectweb.asm.Opcodes.GETFIELD;
import static org.objectweb.asm.Opcodes.ICONST_M1;
import static org.objectweb.asm.Opcodes.IFNE;
import static org.objectweb.asm.Opcodes.IF_ICMPNE;
import static org.objectweb.asm.Opcodes.ILOAD;
import static org.objectweb.asm.Opcodes.INVOKEINTERFACE;
import static org.objectweb.asm.Opcodes.INVOKESPECIAL;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.INVOKEVIRTUAL;
import static org.objectweb.asm.Opcodes.NEW;
import static org.objectweb.asm.Opcodes.PUTFIELD;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V1_8;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.NavigableMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

/**
 * Generates fast-classes without {@code <clinit>} or {@link MethodHandle} adapters.
 *
 * <p>For single-member hosts (the common case for classes with one constructor and no annotated
 * methods), {@link #build} generates a minimal direct invoker with no index field, trampoline, or
 * signature trie. For multi-member hosts, the generated class implements {@link IntFunction} so its
 * no-arg factory instance creates index-bound invokers directly without a {@code MethodHandle}.
 *
 * @author mcculls@gmail.com (Stuart McCulloch)
 */
final class FastClass extends AbstractGlueGenerator {

  private static final String[] FAST_CLASS_API = {"java/util/function/BiFunction"};

  private static final String[] multiFastClassApi = {
    "java/util/function/BiFunction", "java/util/function/IntFunction"
  };

  private static final String[] fastInvokerMultiApi = {"java/util/function/IntFunction"};

  private static final String FAST_INVOKER_TYPE = Type.getInternalName(FastInvoker.class);

  private static final ClassLoader FAST_INVOKER_LOADER = FastInvoker.class.getClassLoader();

  private static final Module FAST_INVOKER_MODULE = FastInvoker.class.getModule();

  // Initialization-on-demand so standard single-classloader servers never allocate a LoadingCache.
  private static final class LoaderVisibilityCacheHolder {
    static final LoadingCache<ClassLoader, Boolean> CACHE =
        CacheBuilder.newBuilder()
            .weakKeys()
            .build(
                new CacheLoader<ClassLoader, Boolean>() {
                  @Override
                  public Boolean load(ClassLoader loader) {
                    try {
                      return Class.forName(FastInvoker.class.getName(), false, loader)
                          == FastInvoker.class;
                    } catch (ClassNotFoundException | LinkageError | SecurityException e) {
                      return false;
                    }
                  }
                });
  }

  private static final String[] directInvokerNames = {
    "invoke0", "invoke1", "invoke2", "invoke3", "invoke4", "invoke5", "invoke6"
  };

  private static final String[] directInvokerDescriptors = {
    "(Ljava/lang/Object;)Ljava/lang/Object;",
    "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
        + "Ljava/lang/Object;",
    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
        + "Ljava/lang/Object;)Ljava/lang/Object;",
    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
        + "Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
  };

  private static final String RAW_INVOKER_DESCRIPTOR =
      "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";

  private static final String INT_FUNCTION_DESCRIPTOR = "(I)Ljava/lang/Object;";

  private static final String OBJECT_ARRAY_TYPE = Type.getInternalName(Object[].class);

  private final boolean hostIsInterface;

  FastClass(Class<?> hostClass) {
    super(hostClass, FASTCLASS_BY_GUICE_MARKER);
    hostIsInterface = hostClass.isInterface();
  }

  /**
   * Returns true if a generated fast-class defined for {@code hostClass} can safely extend Guice's
   * {@link FastInvoker} class without breaking classloader isolation (e.g. OSGi bundles with
   * distinct Guice versions or bootstrap JDK classes) or JPMS module encapsulation.
   */
  @SuppressWarnings("ReferenceEquality") // Intentional ClassLoader identity check.
  private static boolean canExtendFastInvoker(Class<?> hostClass) {
    ClassLoader hostLoader = hostClass.getClassLoader();
    if (hostLoader == FAST_INVOKER_LOADER) {
      return isFastInvokerAccessibleFrom(hostClass);
    } else if (hostLoader == null) {
      return false;
    } else {
      return isFastInvokerAccessibleFrom(hostClass)
          && LoaderVisibilityCacheHolder.CACHE.getUnchecked(hostLoader);
    }
  }

  private static boolean isFastInvokerAccessibleFrom(Class<?> hostClass) {
    if (!ClassDefining.hasPackageAccess()) {
      // ChildClassDefiner defines fast-classes in a child loader's unnamed module, which can read
      // all named modules but only access unqualified exports from a named Guice module.
      return !FAST_INVOKER_MODULE.isNamed()
          || FAST_INVOKER_MODULE.isExported(FastInvoker.class.getPackageName());
    }
    Module hostModule = hostClass.getModule();
    return hostModule.equals(FAST_INVOKER_MODULE)
        || (!hostModule.isNamed() && !FAST_INVOKER_MODULE.isNamed())
        || (hostModule.canRead(FAST_INVOKER_MODULE)
            && FAST_INVOKER_MODULE.isExported(FastInvoker.class.getPackageName(), hostModule));
  }

  /**
   * Builds a fast-class without generating a {@code <clinit>} or {@link MethodHandle} adapter.
   *
   * <p>For single-member hosts (the common case for classes with one constructor and no annotated
   * methods), generates a minimal direct invoker without an index field, trampoline, tableswitch,
   * or signature trie. For multi-member hosts, implements {@link IntFunction} on the generated
   * class so bound invokers can be instantiated directly without {@code MethodHandle}.
   */
  @SuppressWarnings("unchecked") // Generated fast-class implements BiFunction and IntFunction.
  Function<String, BiFunction<Object, Object[], Object>> build(
      NavigableMap<String, Executable> glueMap) {
    int size = glueMap.size();
    if (size == 0) {
      return signature -> null;
    } else if (size == 1) {
      String onlySignature = glueMap.firstKey();
      Executable onlyMember = glueMap.firstEntry().getValue();
      BiFunction<Object, Object[], Object> invoker;
      try {
        byte[] bytecode = generateSingleMemberFastClass(onlyMember);
        Class<?> glueClass = ClassDefining.define(hostClass, bytecode);
        invoker =
            (BiFunction<Object, Object[], Object>) glueClass.getDeclaredConstructor().newInstance();
      } catch (Throwable e) {
        throw new GlueException("Problem generating " + proxyName, e);
      }
      return signature -> onlySignature.equals(signature) ? invoker : null;
    } else {
      IntFunction<BiFunction<Object, Object[], Object>> invokerFactory;
      try {
        byte[] bytecode = generateGlue(glueMap.values());
        Class<?> glueClass = ClassDefining.define(hostClass, bytecode);
        invokerFactory =
            (IntFunction<BiFunction<Object, Object[], Object>>)
                glueClass.getDeclaredConstructor().newInstance();
      } catch (Throwable e) {
        throw new GlueException("Problem generating " + proxyName, e);
      }

      ToIntFunction<String> signatureTable = ImmutableStringTrie.buildTrie(glueMap.keySet());
      return signature -> {
        int index = signatureTable.applyAsInt(signature);
        return index >= 0 ? invokerFactory.apply(index) : null;
      };
    }
  }

  private byte[] generateSingleMemberFastClass(Executable member) {
    ClassWriter cw = new ClassWriter(COMPUTE_MAXS);
    MethodVisitor mv;

    boolean extendFastInvoker = canExtendFastInvoker(hostClass);
    String superName = extendFastInvoker ? FAST_INVOKER_TYPE : "java/lang/Object";
    String[] interfaces = extendFastInvoker ? null : FAST_CLASS_API;

    cw.visit(V1_8, PUBLIC | FINAL | ACC_SUPER, proxyName, null, superName, interfaces);
    cw.visitSource(GENERATED_SOURCE, null);

    mv = cw.visitMethod(PUBLIC, "<init>", "()V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false);
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();

    mv = cw.visitMethod(PUBLIC, "apply", RAW_INVOKER_DESCRIPTOR, null, null);
    mv.visitCode();
    if (member.getParameterCount() > 0) {
      // Narrow slot 2 from Object to Object[] so unpackArguments passes bytecode verification.
      mv.visitVarInsn(ALOAD, 2);
      mv.visitTypeInsn(CHECKCAST, OBJECT_ARRAY_TYPE);
      mv.visitVarInsn(ASTORE, 2);
    }
    generateMemberInvoker(mv, member, /* directArgs= */ false);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();

    if (extendFastInvoker) {
      int arity = member.getParameterCount();
      if (arity <= FastInvoker.MAX_ARITY) {
        mv =
            cw.visitMethod(
                PUBLIC, directInvokerNames[arity], directInvokerDescriptors[arity], null, null);
        mv.visitCode();
        generateMemberInvoker(mv, member, /* directArgs= */ true);
        mv.visitInsn(ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
      }
    }

    cw.visitEnd();
    return cw.toByteArray();
  }

  @Override
  protected byte[] generateGlue(Collection<Executable> members) {
    ClassWriter cw = new ClassWriter(COMPUTE_MAXS);
    MethodVisitor mv;

    boolean extendFastInvoker = canExtendFastInvoker(hostClass);
    String superName = extendFastInvoker ? FAST_INVOKER_TYPE : "java/lang/Object";
    String[] interfaces = extendFastInvoker ? fastInvokerMultiApi : multiFastClassApi;

    // target Java8 because that's all we need for the generated trampoline code
    cw.visit(V1_8, PUBLIC | FINAL | ACC_SUPER, proxyName, null, superName, interfaces);
    cw.visitSource(GENERATED_SOURCE, null);

    cw.visitField(PRIVATE | FINAL, "index", "I", null, null).visitEnd();

    // no-arg constructor for the IntFunction factory instance
    mv = cw.visitMethod(PUBLIC, "<init>", "()V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false);
    mv.visitInsn(ICONST_M1);
    mv.visitFieldInsn(PUTFIELD, proxyName, "index", "I");
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();

    // fast-class constructor that takes an index and binds it
    mv = cw.visitMethod(PRIVATE, "<init>", "(I)V", null, null);
    mv.visitCode();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitInsn(DUP);
    mv.visitMethodInsn(INVOKESPECIAL, superName, "<init>", "()V", false);
    mv.visitVarInsn(ILOAD, 1);
    mv.visitFieldInsn(PUTFIELD, proxyName, "index", "I");
    mv.visitInsn(RETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();

    // IntFunction.apply(int index) -> new FastClass(index)
    mv = cw.visitMethod(PUBLIC, "apply", INT_FUNCTION_DESCRIPTOR, null, null);
    mv.visitCode();
    mv.visitTypeInsn(NEW, proxyName);
    mv.visitInsn(DUP);
    mv.visitVarInsn(ILOAD, 1);
    mv.visitMethodInsn(INVOKESPECIAL, proxyName, "<init>", "(I)V", false);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();

    // fast-class invoker function that takes a context object and argument array
    mv = cw.visitMethod(PUBLIC, "apply", RAW_INVOKER_DESCRIPTOR, null, null);
    mv.visitCode();
    // combine bound index with context object and argument array
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(GETFIELD, proxyName, "index", "I");
    mv.visitVarInsn(ALOAD, 1);
    mv.visitVarInsn(ALOAD, 2);
    mv.visitTypeInsn(CHECKCAST, OBJECT_ARRAY_TYPE);
    // call into the shared trampoline
    mv.visitMethodInsn(INVOKESTATIC, proxyName, TRAMPOLINE_NAME, TRAMPOLINE_DESCRIPTOR, false);
    mv.visitInsn(ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();

    if (extendFastInvoker) {
      generateDirectInvokers(cw, members);
    }

    generateTrampoline(cw, members);

    cw.visitEnd();
    return cw.toByteArray();
  }

  /**
   * Generates zero-array {@code invoke0..invoke6} overrides for constructors and annotated methods
   * passed by {@link ClassBuilding#buildFastClass} when their arity does not exceed {@link
   * FastInvoker#MAX_ARITY}.
   */
  private void generateDirectInvokers(ClassWriter cw, Collection<Executable> members) {
    if (members.isEmpty()) {
      return;
    }

    Executable[][] bucketMembers = null;
    int[][] bucketIndices = null;
    int[] counts = null;

    int memberIndex = 0;
    for (Executable member : members) {
      int arity = member.getParameterCount();
      if (arity <= FastInvoker.MAX_ARITY) {
        if (counts == null) {
          bucketMembers = new Executable[FastInvoker.MAX_ARITY + 1][];
          bucketIndices = new int[FastInvoker.MAX_ARITY + 1][];
          counts = new int[FastInvoker.MAX_ARITY + 1];
        }
        int pos = counts[arity]++;
        Executable[] m = bucketMembers[arity];
        int[] idx = bucketIndices[arity];
        if (m == null) {
          m = new Executable[4];
          idx = new int[4];
          bucketMembers[arity] = m;
          bucketIndices[arity] = idx;
        } else if (pos == m.length) {
          m = Arrays.copyOf(m, pos * 2);
          idx = Arrays.copyOf(idx, pos * 2);
          bucketMembers[arity] = m;
          bucketIndices[arity] = idx;
        }
        m[pos] = member;
        idx[pos] = memberIndex;
      }
      memberIndex++;
    }

    if (counts == null) {
      return;
    }
    for (int arity = 0; arity <= FastInvoker.MAX_ARITY; arity++) {
      int count = counts[arity];
      if (count > 0) {
        generateDirectInvokerMethod(cw, arity, bucketMembers[arity], bucketIndices[arity], count);
      }
    }
  }

  private void generateDirectInvokerMethod(
      ClassWriter cw, int arity, Executable[] arityMembers, int[] indices, int count) {
    MethodVisitor mv =
        cw.visitMethod(
            PUBLIC, directInvokerNames[arity], directInvokerDescriptors[arity], null, null);
    mv.visitCode();

    Label fallbackLabel = new Label();
    mv.visitVarInsn(ALOAD, 0);
    mv.visitFieldInsn(GETFIELD, proxyName, "index", "I");

    if (count == 1) {
      int onlyIndex = indices[0];
      if (onlyIndex == 0) {
        mv.visitJumpInsn(IFNE, fallbackLabel);
      } else {
        pushInteger(mv, onlyIndex);
        mv.visitJumpInsn(IF_ICMPNE, fallbackLabel);
      }
      generateMemberInvoker(mv, arityMembers[0], /* directArgs= */ true);
      mv.visitInsn(ARETURN);
    } else {
      Label[] caseLabels = new Label[count];
      Arrays.setAll(caseLabels, i -> new Label());
      // `indices` is strictly increasing because members are scanned in index order.
      int minIdx = indices[0];
      int maxIdx = indices[count - 1];
      if ((long) maxIdx - minIdx + 1 <= 2L * count) {
        Label[] table = new Label[maxIdx - minIdx + 1];
        Arrays.fill(table, fallbackLabel);
        for (int i = 0; i < count; i++) {
          table[indices[i] - minIdx] = caseLabels[i];
        }
        mv.visitTableSwitchInsn(minIdx, maxIdx, fallbackLabel, table);
      } else {
        int[] keys = indices.length == count ? indices : Arrays.copyOf(indices, count);
        mv.visitLookupSwitchInsn(fallbackLabel, keys, caseLabels);
      }
      for (int i = 0; i < count; i++) {
        mv.visitLabel(caseLabels[i]);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        generateMemberInvoker(mv, arityMembers[i], /* directArgs= */ true);
        mv.visitInsn(ARETURN);
      }
    }

    mv.visitLabel(fallbackLabel);
    mv.visitFrame(F_SAME, 0, null, 0, null);
    mv.visitVarInsn(ALOAD, 0);
    mv.visitVarInsn(ALOAD, 1);
    for (int p = 0; p < arity; p++) {
      mv.visitVarInsn(ALOAD, 2 + p);
    }
    mv.visitMethodInsn(
        INVOKESPECIAL,
        FAST_INVOKER_TYPE,
        directInvokerNames[arity],
        directInvokerDescriptors[arity],
        false);
    mv.visitInsn(ARETURN);

    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  private void generateMemberInvoker(MethodVisitor mv, Executable member, boolean directArgs) {
    if (member instanceof Constructor<?>) {
      generateConstructorInvoker(mv, (Constructor<?>) member, directArgs);
    } else {
      generateMethodInvoker(mv, (Method) member, directArgs);
    }
  }

  @Override
  protected void generateConstructorInvoker(MethodVisitor mv, Constructor<?> constructor) {
    generateConstructorInvoker(mv, constructor, /* directArgs= */ false);
  }

  private void generateConstructorInvoker(
      MethodVisitor mv, Constructor<?> constructor, boolean directArgs) {
    mv.visitTypeInsn(NEW, hostName);
    mv.visitInsn(DUP);

    // fast-class constructor invokers don't use the context object

    if (directArgs) {
      unpackDirectArguments(mv, constructor.getParameterTypes());
    } else {
      unpackArguments(mv, constructor.getParameterTypes());
    }

    mv.visitMethodInsn(
        INVOKESPECIAL, hostName, "<init>", Type.getConstructorDescriptor(constructor), false);
  }

  @Override
  protected void generateMethodInvoker(MethodVisitor mv, Method method) {
    generateMethodInvoker(mv, method, /* directArgs= */ false);
  }

  private void generateMethodInvoker(MethodVisitor mv, Method method, boolean directArgs) {

    int invokeOpcode;
    if ((method.getModifiers() & STATIC) == 0) {
      // context object is the instance whose method we want to call (local slot 1 in both
      // GUICE$TRAMPOLINE and FastInvoker.invoke0..invoke6).
      mv.visitVarInsn(ALOAD, 1);
      mv.visitTypeInsn(CHECKCAST, hostName);
      invokeOpcode = hostIsInterface ? INVOKEINTERFACE : INVOKEVIRTUAL;
    } else {
      // fast-class static method invokers don't use the context object
      invokeOpcode = INVOKESTATIC;
    }

    if (directArgs) {
      unpackDirectArguments(mv, method.getParameterTypes());
    } else {
      unpackArguments(mv, method.getParameterTypes());
    }

    mv.visitMethodInsn(
        invokeOpcode,
        hostName,
        method.getName(),
        Type.getMethodDescriptor(method),
        hostIsInterface);

    Class<?> returnType = method.getReturnType();
    if (returnType == void.class) {
      mv.visitInsn(ACONST_NULL);
    } else if (returnType.isPrimitive()) {
      box(mv, Type.getType(returnType));
    }
  }

  @Override
  protected MethodHandle lookupInvokerTable(Class<?> glueClass) {
    throw new UnsupportedOperationException("FastClass uses build() instead of glue()");
  }
}
