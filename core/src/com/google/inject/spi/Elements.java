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

package com.google.inject.spi;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.inject.internal.InternalFlags.getIncludeStackTraceOption;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.inject.AbstractModule;
import com.google.inject.Binder;
import com.google.inject.Binding;
import com.google.inject.Key;
import com.google.inject.MembersInjector;
import com.google.inject.Module;
import com.google.inject.PrivateBinder;
import com.google.inject.PrivateModule;
import com.google.inject.Provider;
import com.google.inject.Scope;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.binder.AnnotatedBindingBuilder;
import com.google.inject.binder.AnnotatedConstantBindingBuilder;
import com.google.inject.binder.AnnotatedElementBuilder;
import com.google.inject.internal.AbstractBindingBuilder;
import com.google.inject.internal.BindingBuilder;
import com.google.inject.internal.ConstantBindingBuilderImpl;
import com.google.inject.internal.Errors;
import com.google.inject.internal.ExposureBuilder;
import com.google.inject.internal.GuiceInternal;
import com.google.inject.internal.InternalClassesToSkipSources;
import com.google.inject.internal.InternalFlags.IncludeStackTraceOption;
import com.google.inject.internal.MoreTypes;
import com.google.inject.internal.PrivateElementsImpl;
import com.google.inject.internal.ProviderMethod;
import com.google.inject.internal.ProviderMethodsModule;
import com.google.inject.internal.util.SourceProvider;
import com.google.inject.internal.util.StackTraceElements;
import com.google.inject.matcher.Matcher;
import com.google.inject.multibindings.MapBinder;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.util.Modules;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.aopalliance.intercept.MethodInterceptor;

/**
 * Exposes elements of a module so they can be inspected, validated or {@link
 * Element#applyTo(Binder) rewritten}.
 *
 * @author jessewilson@google.com (Jesse Wilson)
 * @since 2.0
 */
public final class Elements {

  private static final BindingTargetVisitor<Object, Object> GET_INSTANCE_VISITOR =
      new DefaultBindingTargetVisitor<Object, Object>() {
        @Override
        public Object visit(InstanceBinding<?> binding) {
          return binding.getInstance();
        }

        @Override
        protected Object visitOther(Binding<?> binding) {
          throw new IllegalArgumentException();
        }
      };

  /** Records the elements executed by {@code modules}. */
  public static List<Element> getElements(Module... modules) {
    return getElements(Stage.DEVELOPMENT, Arrays.asList(modules));
  }

  /** Records the elements executed by {@code modules}. */
  public static List<Element> getElements(Stage stage, Module... modules) {
    return getElements(stage, Arrays.asList(modules));
  }

  /** Records the elements executed by {@code modules}. */
  public static List<Element> getElements(Iterable<? extends Module> modules) {
    return getElements(Stage.DEVELOPMENT, modules);
  }

  /** Records the elements executed by {@code modules}. */
  public static List<Element> getElements(Stage stage, Iterable<? extends Module> modules) {
    RecordingBinder binder = new RecordingBinder(stage);
    for (Module module : modules) {
      binder.install(module);
    }
    // Snapshot pre-scan private binders so private modules installed during scanning are not
    // scanned, while still being tracked for cleanup in releaseInternalState().
    int preScanPrivateBinders = binder.privateBinders.size();
    binder.scanForAnnotatedMethods();
    for (int i = 0; i < preScanPrivateBinders; i++) {
      binder.privateBinders.get(i).scanForAnnotatedMethods();
    }
    binder.permitMapConstruction.finish();
    // Free the memory consumed by the stack trace elements cache
    StackTraceElements.clearCache();
    // Snapshot the returned element list before clearing RecordingBinder's build-only state so any
    // leaked Binder reference (including skipSources/withSource clones) cannot retain modules,
    // scanners, or pre-processed elements past injector creation. Each child PrivateElementsImpl is
    // frozen first so PrivateElements.getElements() and getExposedKeys() stay intact.
    List<Element> result = Collections.unmodifiableList(new ArrayList<>(binder.elements));
    binder.releaseInternalState();
    return result;
  }

  /** Returns a list of the top-level modules installed by the input {@code module}. */
  public static List<Module> getInstalledModules(Stage stage, Module module) {
    if (module.equals(Modules.EMPTY_MODULE)) {
      return ImmutableList.of();
    }
    RecordTopLevelModulesBinder binder = new RecordTopLevelModulesBinder(stage);
    binder.record(module);
    return ImmutableList.copyOf(binder.topLevelModules);
  }

  // TODO(user): Consider moving the RecordingBinder to com.google.inject.internal and removing these
  // internal 'friend' methods.
  /**
   * Internal version of Binder.withSource for establishing a trusted ElementSource chain for
   * source-restricting bindings that are re-written using {@link Element#applyTo}.
   *
   * <p>Using Binder.withSource is not trustworthy because it's a public API that external users can
   * use to spoof the original ElementSource of a binding by calling withSource(bogusElementSource).
   *
   * @since 5.0
   */
  public static Binder withTrustedSource(
      GuiceInternal guiceInternal, Binder binder, Object source) {
    checkNotNull(guiceInternal);
    if (binder instanceof RecordingBinder) {
      return ((RecordingBinder) binder).withTrustedSource(source);
    }
    // Preserve existing (untrusted) behavior for non-standard Binder implementations.
    return binder.withSource(source);
  }

  private static class ElementsAsModule implements Module {
    private final Iterable<? extends Element> elements;

    ElementsAsModule(Iterable<? extends Element> elements) {
      this.elements = elements;
    }

    @Override
    public void configure(Binder binder) {
      for (Element element : elements) {
        element.applyTo(binder);
      }
    }
  }

  /** Returns the module composed of {@code elements}. */
  public static Module getModule(final Iterable<? extends Element> elements) {
    return new ElementsAsModule(elements);
  }

  @SuppressWarnings("unchecked")
  static <T> BindingTargetVisitor<T, T> getInstanceVisitor() {
    return (BindingTargetVisitor<T, T>) GET_INSTANCE_VISITOR;
  }

  private static class ModuleInfo {
    private final ModuleSource moduleSource;
    private final boolean skipScanning;

    private ModuleInfo(ModuleSource moduleSource, boolean skipScanning) {
      this.moduleSource = moduleSource;
      this.skipScanning = skipScanning;
    }
  }

  private static class RecordingBinder implements Binder, PrivateBinder {
    private static final ImmutableSet<Class<?>> CLASSES_TO_SKIP =
        ImmutableSet.<Class<?>>builder()
            .add(
                Elements.class,
                RecordingBinder.class,
                AbstractModule.class,
                ConstantBindingBuilderImpl.class,
                AbstractBindingBuilder.class,
                BindingBuilder.class,
                MapBinder.class,
                Multibinder.class,
                OptionalBinder.class)
            .addAll(InternalClassesToSkipSources.classesToSkipSources())
            .build();

    private static final SourceProvider DEFAULT_SOURCE_PROVIDER =
        SourceProvider.DEFAULT_INSTANCE.plusSkippedClasses(
            CLASSES_TO_SKIP.toArray(new Class<?>[0]));

    // Fallback ModuleSource assigned to shared ActiveModuleSource holders during
    // releaseInternalState() so leaked clones/scanners drop ModuleSource and PermitMap references
    // without breaking ElementSource construction, while uninitialized/root binders stay fail-fast.
    private static final ModuleSource RELEASED_MODULE_SOURCE =
        new ModuleSource(Elements.class, /* permitMap= */ null);

    private final Stage stage;
    private final Map<Module, ModuleInfo> modules;
    private final List<Element> elements;
    private final Object source;
    private final SourceProvider sourceProvider;
    private final Set<ModuleAnnotatedMethodScanner> scanners;
    /** The binder where exposed bindings will be created */
    private final RecordingBinder parent;

    /**
     * Mutable holder for a private binder's {@link PrivateElementsImpl}, shared across {@code
     * skipSources}/{@code withSource} clones so {@link RecordingBinder#releaseInternalState()}
     * disconnects {@link PrivateElementsImpl} (and its frozen elements/child injector) from all
     * clones at once.
     */
    private static final class PrivateElementsRef {
      PrivateElementsImpl value;

      PrivateElementsRef(PrivateElementsImpl value) {
        this.value = value;
      }
    }

    private final PrivateElementsRef privateElements;

    /**
     * All child private binders, so we can scan pre-scan children and release build-only state on
     * all of them (including any created during module scanning).
     */
    private final List<RecordingBinder> privateBinders;

    private final BindingSourceRestriction.PermitMapConstruction permitMapConstruction;

    /**
     * Mutable holder for a module activation's {@link ModuleSource}, shared with {@code
     * skipSources}/{@code withSource}/{@code withTrustedSource} clones created during that
     * activation so {@link RecordingBinder#releaseInternalState()} clears {@link ModuleSource}
     * references across clones as well without overwriting an outer clone's source when entering a
     * child module.
     */
    private static final class ActiveModuleSource {
      ModuleSource value;

      ActiveModuleSource(ModuleSource value) {
        this.value = value;
      }
    }

    /** The current modules stack */
    private ActiveModuleSource activeModuleSource = null;

    private final List<ActiveModuleSource> activeModuleSources;

    /**
     * Mutable scanner state shared across a {@link RecordingBinder}, its {@code skipSources}/{@code
     * withSource} clones, and its private children so {@link
     * RecordingBinder#releaseInternalState()} clears scanner references for all clones at once.
     */
    private static final class ScanState {
      /**
       * The current scanner.
       *
       * <p>Note that scanners cannot nest, ie. a scanner cannot install a module that requires
       * scanning - except the built-in {@code @Provides*} methods. The built-in scanner isn't
       * tracked by this variable, only custom scanners are.
       */
      ModuleAnnotatedMethodScanner scannerSource = null;

      ModuleAnnotatedMethodScanner currentScanner = null;
    }

    private final ScanState scanState;
    private boolean trustedSource = false;

    private RecordingBinder(Stage stage) {
      this.stage = stage;
      this.modules = Maps.newLinkedHashMap();
      this.scanners = Sets.newLinkedHashSet();
      this.elements = Lists.newArrayList();
      this.source = null;
      this.sourceProvider = DEFAULT_SOURCE_PROVIDER;
      this.parent = null;
      this.privateElements = null;
      this.privateBinders = Lists.newArrayList();
      this.activeModuleSources = Lists.newArrayList();
      this.permitMapConstruction = new BindingSourceRestriction.PermitMapConstruction();
      this.scanState = new ScanState();
    }

    /** Creates a recording binder that's backed by {@code prototype}. */
    private RecordingBinder(
        RecordingBinder prototype,
        Object source,
        SourceProvider sourceProvider,
        boolean trustedSource) {
      checkArgument(source == null ^ sourceProvider == null);

      this.stage = prototype.stage;
      this.modules = prototype.modules;
      this.elements = prototype.elements;
      this.scanners = prototype.scanners;
      this.source = source;
      this.trustedSource = trustedSource;
      this.activeModuleSource = prototype.activeModuleSource;
      this.activeModuleSources = prototype.activeModuleSources;
      this.sourceProvider = sourceProvider;
      this.parent = prototype.parent;
      this.privateElements = prototype.privateElements;
      this.privateBinders = prototype.privateBinders;
      this.permitMapConstruction = prototype.permitMapConstruction;
      this.scanState = prototype.scanState;
    }

    /** Creates a private recording binder. */
    private RecordingBinder(RecordingBinder parent, PrivateElementsImpl privateElements) {
      this.stage = parent.stage;
      this.modules = Maps.newLinkedHashMap();
      this.scanners = Sets.newLinkedHashSet();
      this.elements = privateElements.getElementsMutable();
      this.source = parent.source;
      this.activeModuleSource = parent.activeModuleSource;
      this.activeModuleSources = parent.activeModuleSources;
      this.sourceProvider = parent.sourceProvider;
      this.parent = parent;
      this.privateElements = new PrivateElementsRef(privateElements);
      this.privateBinders = parent.privateBinders;
      this.permitMapConstruction = parent.permitMapConstruction;
      this.scanState = parent.scanState;
    }

    @Override
    public void bindInterceptor(
        Matcher<? super Class<?>> classMatcher,
        Matcher<? super Method> methodMatcher,
        MethodInterceptor... interceptors) {
      elements.add(
          new InterceptorBinding(getElementSource(), classMatcher, methodMatcher, interceptors));
    }

    @Override
    public void bindScope(Class<? extends Annotation> annotationType, Scope scope) {
      elements.add(new ScopeBinding(getElementSource(), annotationType, scope));
    }

    @Override
    @SuppressWarnings("unchecked") // it is safe to use the type literal for the raw type
    public void requestInjection(Object instance) {
      checkNotNull(instance, "instance");
      requestInjection((TypeLiteral<Object>) TypeLiteral.get(instance.getClass()), instance);
    }

    @Override
    public <T> void requestInjection(TypeLiteral<T> type, T instance) {
      checkNotNull(instance, "instance");
      elements.add(
          new InjectionRequest<T>(
              getElementSource(), MoreTypes.canonicalizeForKey(type), instance));
    }

    @Override
    public <T> MembersInjector<T> getMembersInjector(final TypeLiteral<T> typeLiteral) {
      final MembersInjectorLookup<T> element =
          new MembersInjectorLookup<T>(
              getElementSource(), MoreTypes.canonicalizeForKey(typeLiteral));
      elements.add(element);
      return element.getMembersInjector();
    }

    @Override
    public <T> MembersInjector<T> getMembersInjector(Class<T> type) {
      return getMembersInjector(TypeLiteral.get(type));
    }

    @Override
    public void bindListener(Matcher<? super TypeLiteral<?>> typeMatcher, TypeListener listener) {
      elements.add(new TypeListenerBinding(getElementSource(), listener, typeMatcher));
    }

    @Override
    public void bindListener(
        Matcher<? super Binding<?>> bindingMatcher, ProvisionListener... listeners) {
      elements.add(new ProvisionListenerBinding(getElementSource(), bindingMatcher, listeners));
    }

    @Override
    public void requestStaticInjection(Class<?>... types) {
      for (Class<?> type : types) {
        elements.add(new StaticInjectionRequest(getElementSource(), type));
      }
    }

    /**
     * Applies all scanners to the modules we've installed. We skip certain PrivateModules because
     * store them in more than one Modules map and only want to process them through one of the
     * maps. (They're stored in both maps to prevent a module from being installed more than once.)
     */
    void scanForAnnotatedMethods() {
      Iterable<ModuleAnnotatedMethodScanner> scanners = getAllScanners();
      // Note: we must iterate over a copy of the modules because calling install(..)
      // will mutate modules, otherwise causing a ConcurrentModificationException.
      for (Map.Entry<Module, ModuleInfo> entry : Maps.newLinkedHashMap(modules).entrySet()) {
        Module module = entry.getKey();
        ModuleInfo info = entry.getValue();
        if (info.skipScanning) {
          continue;
        }
        for (ModuleAnnotatedMethodScanner scanner : scanners) {
          scanState.currentScanner = scanner;
          setCurrentModuleSource(entry.getValue().moduleSource);
          permitMapConstruction.restoreCurrentModulePermits(currentModuleSource());
          try {
            install(ProviderMethodsModule.forModule(module, scanner));
          } catch (RuntimeException e) {
            Collection<Message> messages = Errors.getMessagesFromThrowable(e);
            if (!messages.isEmpty()) {
              elements.addAll(messages);
            } else {
              addError(e);
            }
          }
        }
      }
      scanState.currentScanner = null;
      activeModuleSource = null;
    }

    @Override
    public void install(Module module) {
      // Ignore duplicate installations of the same module instance.
      if (modules.containsKey(module)) {
        return;
      }
      // Whether the module installed is a ProviderMethodModule for a custom scanner.
      boolean customScanner = false;
      ModuleAnnotatedMethodScanner previousScannerSource = null;
      ActiveModuleSource previousModuleSource = activeModuleSource;
      Class<?> newModuleClass = null;
      RecordingBinder binder = this;
      // Update the module source for the new module
      if (module instanceof ProviderMethodsModule) {
        ProviderMethodsModule providerMethodsModule = (ProviderMethodsModule) module;
        if (!providerMethodsModule.isScanningBuiltInProvidesMethods()) {
          previousScannerSource = scanState.scannerSource;
          scanState.scannerSource = providerMethodsModule.getScanner();
          customScanner = true;
        }
        // There are two reason's we'd want to get the module source in a ProviderMethodsModule.
        // ModuleAnnotatedMethodScanner lets users scan their own modules for @Provides-like
        // bindings.  If they install the module at a top-level, then moduleSource can be null.
        // Also, if they pass something other than 'this' to it, we'd have the wrong source.
        Class<?> delegateClass = providerMethodsModule.getDelegateModuleClass();
        ModuleSource currentSource = currentModuleSource();
        if (currentSource == null
            || !currentSource.getModuleClassName().equals(delegateClass.getName())) {
          newModuleClass = delegateClass;
        }
      } else {
        if (moduleScanning()) {
          forbidNestedScannerMethods(module);
        }
        newModuleClass = module.getClass();
      }
      if (newModuleClass != null) {
        ModuleSource pushedSource = getModuleSource(newModuleClass);
        setCurrentModuleSource(pushedSource);
        permitMapConstruction.pushModule(newModuleClass, pushedSource);
      }
      boolean skipScanning = false;
      ModuleSource configuredModuleSource = currentModuleSource();
      if (module instanceof PrivateModule) {
        binder = (RecordingBinder) binder.newPrivateBinder();
        // Store the module in the private binder too so we scan for it.
        binder.modules.put(module, new ModuleInfo(configuredModuleSource, false));
        skipScanning = true; // don't scan this module in the parent's module set.
      }
      // Always store this in the parent binder (even if it was a private module)
      // so that we know not to process it again, and so that scanners inherit down.
      modules.put(module, new ModuleInfo(configuredModuleSource, skipScanning));
      try {
        module.configure(binder);
      } catch (RuntimeException e) {
        Collection<Message> messages = Errors.getMessagesFromThrowable(e);
        if (!messages.isEmpty()) {
          elements.addAll(messages);
        } else {
          addError(e);
        }
      }
      binder.install(ProviderMethodsModule.forModule(module));
      // We are done with this module, so undo module source change
      if (newModuleClass != null) {
        activeModuleSource = previousModuleSource;
        permitMapConstruction.popModule();
      }
      // Only wipe the scannerSource once custom scanner installation is finished. This way all
      // bindings created by the custom scanner will have it as their scanner source, including
      // bindings created by the built-in scanner scanning @Provides* methods in modules installed
      // by the custom scanner.
      if (customScanner) {
        scanState.scannerSource = previousScannerSource;
      }
    }

    private void forbidNestedScannerMethods(Module module) {
      for (ModuleAnnotatedMethodScanner scanner : getAllScanners()) {
        ProviderMethodsModule providerMethodsModule =
            (ProviderMethodsModule) ProviderMethodsModule.forModule(module, scanner);
        for (ProviderMethod<?> method : providerMethodsModule.getProviderMethods(this)) {
          addError(
              "Scanner %s is installing a module with %s method. Installing modules with custom "
                  + "provides methods from a ModuleAnnotatedMethodScanner is not supported.",
              scanState.currentScanner, method.getAnnotation().annotationType().getCanonicalName());
        }
      }
    }

    /**
     * Get all scanners registered in this binder and its ancestors.
     *
     * <p>Should only be called during module scanning, because at that point registering new
     * scanners is forbidden.
     */
    private Iterable<ModuleAnnotatedMethodScanner> getAllScanners() {
      if (privateElements == null) {
        return scanners;
      }
      // Private binders have their own set of scanners and they inherit from their parent.
      return Iterables.concat(scanners, parent.getAllScanners());
    }

    @Override
    public Stage currentStage() {
      return stage;
    }

    @Override
    public void addError(String message, Object... arguments) {
      elements.add(new Message(getElementSource(), Errors.format(message, arguments)));
    }

    @Override
    public void addError(Throwable t) {
      String message = "An exception was caught and reported. Message: " + t.getMessage();
      elements.add(new Message(ImmutableList.of((Object) getElementSource()), message, t));
    }

    @Override
    public void addError(Message message) {
      elements.add(message);
    }

    @Override
    public <T> AnnotatedBindingBuilder<T> bind(Key<T> key) {
      BindingBuilder<T> builder =
          new BindingBuilder<T>(this, elements, getElementSource(), MoreTypes.canonicalizeKey(key));
      return builder;
    }

    @Override
    public <T> AnnotatedBindingBuilder<T> bind(TypeLiteral<T> typeLiteral) {
      return bind(Key.get(typeLiteral));
    }

    @Override
    public <T> AnnotatedBindingBuilder<T> bind(Class<T> type) {
      return bind(Key.get(type));
    }

    @Override
    public AnnotatedConstantBindingBuilder bindConstant() {
      return new ConstantBindingBuilderImpl<Void>(this, elements, getElementSource());
    }

    @Override
    public <T> Provider<T> getProvider(final Key<T> key) {
      final ProviderLookup<T> element = new ProviderLookup<>(getElementSource(), key);
      elements.add(element);
      return element.getProvider();
    }

    @Override
    public <T> Provider<T> getProvider(final Dependency<T> dependency) {
      final ProviderLookup<T> element = new ProviderLookup<>(getElementSource(), dependency);
      elements.add(element);
      return element.getProvider();
    }

    @Override
    public <T> Provider<T> getProvider(Class<T> type) {
      return getProvider(Key.get(type));
    }

    @Override
    public void convertToTypes(
        Matcher<? super TypeLiteral<?>> typeMatcher, TypeConverter converter) {
      elements.add(new TypeConverterBinding(getElementSource(), typeMatcher, converter));
    }

    @Override
    public RecordingBinder withSource(final Object source) {
      return source == this.source
          ? this
          : new RecordingBinder(
              this, source, /* sourceProvider= */ null, /* trustedSource= */ false);
    }

    public RecordingBinder withTrustedSource(final Object source) {
      return source == this.source
          ? this
          : new RecordingBinder(
              this, source, /* sourceProvider= */ null, /* trustedSource= */ true);
    }

    @Override
    public RecordingBinder skipSources(Class<?>... classesToSkip) {
      // if a source is specified explicitly, we don't need to skip sources
      if (source != null) {
        return this;
      }

      SourceProvider newSourceProvider = sourceProvider.plusSkippedClasses(classesToSkip);
      return new RecordingBinder(
          this, /* source= */ null, newSourceProvider, /* trustedSource= */ false);
    }

    @Override
    public PrivateBinder newPrivateBinder() {
      PrivateElementsImpl privateElements = new PrivateElementsImpl(getElementSource());
      RecordingBinder binder = new RecordingBinder(this, privateElements);
      elements.add(privateElements);
      // Always track private binders for releaseInternalState(); getElements() snapshots the
      // pre-scan count so private modules installed by scanners are not scanned.
      privateBinders.add(binder);
      return binder;
    }

    @Override
    public void disableCircularProxies() {
      elements.add(new DisableCircularProxiesOption(getElementSource()));
    }

    @Override
    public void requireExplicitBindings() {
      elements.add(new RequireExplicitBindingsOption(getElementSource()));
    }

    @Override
    public void requireAtInjectOnConstructors() {
      elements.add(new RequireAtInjectOnConstructorsOption(getElementSource()));
    }

    @Override
    public void requireExactBindingAnnotations() {
      elements.add(new RequireExactBindingAnnotationsOption(getElementSource()));
    }

    @Override
    public void scanModulesForAnnotatedMethods(ModuleAnnotatedMethodScanner scanner) {
      if (moduleScanning()) {
        addError(
            "Attempting to register ModuleAnnotatedMethodScanner %s from scanner %s. Scanners are"
                + " not allowed to register other scanners.",
            scanState.currentScanner, scanner);
        return;
      }
      scanners.add(scanner);
      elements.add(new ModuleAnnotatedMethodScannerBinding(getElementSource(), scanner));
    }

    @Override
    public void expose(Key<?> key) {
      exposeInternal(key);
    }

    @Override
    public AnnotatedElementBuilder expose(Class<?> type) {
      return exposeInternal(Key.get(type));
    }

    @Override
    public AnnotatedElementBuilder expose(TypeLiteral<?> type) {
      return exposeInternal(Key.get(type));
    }

    private <T> AnnotatedElementBuilder exposeInternal(Key<T> key) {
      PrivateElementsImpl targetPrivateElements =
          privateElements == null ? null : privateElements.value;
      if (targetPrivateElements == null) {
        addError(
            "Cannot expose %s on a standard binder. "
                + "Exposed bindings are only applicable to private binders.",
            key);
        return new AnnotatedElementBuilder() {
          @Override
          public void annotatedWith(Class<? extends Annotation> annotationType) {}

          @Override
          public void annotatedWith(Annotation annotation) {}
        };
      }

      ExposureBuilder<T> builder =
          new ExposureBuilder<T>(this, getElementSource(), MoreTypes.canonicalizeKey(key));
      targetPrivateElements.addExposureBuilder(builder);
      return builder;
    }

    @Nullable
    ModuleSource currentModuleSource() {
      return activeModuleSource == null ? null : activeModuleSource.value;
    }

    final void setCurrentModuleSource(ModuleSource moduleSource) {
      ActiveModuleSource ref = new ActiveModuleSource(moduleSource);
      activeModuleSources.add(ref);
      this.activeModuleSource = ref;
    }

    protected ModuleSource getModuleSource(Class<?> module) {
      ModuleSource current = currentModuleSource();
      if (current == null) {
        return new ModuleSource(module, permitMapConstruction.getPermitMap());
      }
      return current.createChild(module);
    }

    private ElementSource getElementSource() {
      // The element original source
      ElementSource originalSource = null;
      // The element declaring source
      Object declaringSource = source;
      ModuleSource currentModuleSource = currentModuleSource();
      if (declaringSource instanceof ElementSource) {
        originalSource = (ElementSource) declaringSource;
        declaringSource = originalSource.getDeclaringSource();
      }
      if (declaringSource == null) {
        IncludeStackTraceOption stackTraceOption = getIncludeStackTraceOption();
        if (stackTraceOption == IncludeStackTraceOption.ONLY_FOR_DECLARING_SOURCE) {
          StackTraceElement callingSource = sourceProvider.getCaller();
          // If we've traversed past all reasonable sources and into our internal code, then we
          // don't know the source.
          if (callingSource
                  .getClassName()
                  .equals("com.google.inject.internal.InjectorShell$Builder")
              && callingSource.getMethodName().equals("build")) {
            declaringSource = SourceProvider.UNKNOWN_SOURCE;
          } else {
            declaringSource = callingSource;
          }
        } else {
          // As neither 'declaring source' nor 'call stack' is available use 'module source'
          declaringSource =
              sourceProvider.getFromClassNames(currentModuleSource.getModuleClassNames());
        }
      }
      // Build the binding call stack
      return new ElementSource(
          originalSource,
          trustedSource,
          declaringSource,
          currentModuleSource,
          scanState.scannerSource);
    }

    /** Returns if the binder is in the module scanning phase. */
    private boolean moduleScanning() {
      return scanState.currentScanner != null;
    }

    /**
     * Releases build-only collections and references after {@link Elements#getElements} finishes so
     * any leaked {@link Binder} reference (including {@code skipSources}/{@code withSource} clones
     * that share these collections) cannot retain modules, scanners, or pre-processed elements.
     */
    private void releaseInternalState() {
      for (RecordingBinder child : privateBinders) {
        // Freeze PrivateElementsImpl before clearing child.elements and detaching the shared
        // PrivateElementsRef so PrivateElements retains its ImmutableList snapshot and drops
        // ExposureBuilder -> Binder references while leaked PrivateBinders cannot pin it.
        PrivateElementsImpl childPrivateElements = child.privateElements.value;
        var unusedElements = childPrivateElements.getElements();
        var unusedExposedKeys = childPrivateElements.getExposedKeys();
        child.privateElements.value = null;
        child.modules.clear();
        child.scanners.clear();
        clearList(child.elements);
      }
      for (ActiveModuleSource moduleSourceRef : activeModuleSources) {
        moduleSourceRef.value = RELEASED_MODULE_SOURCE;
      }
      clearList(activeModuleSources);
      clearList(privateBinders);
      modules.clear();
      scanners.clear();
      activeModuleSource = null;
      scanState.currentScanner = null;
      scanState.scannerSource = null;
      clearList(elements);
    }

    private static void clearList(List<?> list) {
      list.clear();
      if (list instanceof ArrayList) {
        ((ArrayList<?>) list).trimToSize();
      }
    }

    @Override
    public String toString() {
      return "Binder";
    }
  }

  /** Records top-level modules installed by a parent module. */
  private static class RecordTopLevelModulesBinder extends RecordingBinder {

    private final LinkedHashSet<Module> topLevelModules = new LinkedHashSet<>();

    RecordTopLevelModulesBinder(Stage stage) {
      super(stage);
    }

    private void record(Module module) {
      // Prepare a moduleSource for bind(..) calls in this module,
      // which require a moduleSource. The result of the bind(..)
      // calls are thrown away, but they still need to be processed
      // to discover any of the install(..) calls.
      setCurrentModuleSource(getModuleSource(module.getClass()));
      module.configure(this);
    }

    @Override
    public void install(Module module) {
      // Only record the module, but do not install it.
      topLevelModules.add(module);
    }
  }
}
