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

package com.google.inject.spi;

import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

import com.google.common.collect.ImmutableList;
import com.google.inject.AbstractModule;
import com.google.inject.Stage;
import com.google.inject.name.Names;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Package-local SPI tests for {@code ModuleSource} interning via {@code BuildInterner}. */
@RunWith(JUnit4.class)
public final class ModuleSourceInternerTest {

  private static class NamedStringModule extends AbstractModule {
    private final String name;

    NamedStringModule(String name) {
      this.name = name;
    }

    @Override
    protected void configure() {
      bind(String.class).annotatedWith(Names.named(name)).toInstance(name);
    }
  }

  @Test
  public void elementsGetElements_internsModuleSourceAcrossSiblings() {
    List<Element> elements =
        Elements.getElements(
            Stage.DEVELOPMENT,
            ImmutableList.of(new NamedStringModule("one"), new NamedStringModule("two")));

    ElementSource firstSource = (ElementSource) elements.get(0).getSource();
    ElementSource secondSource = (ElementSource) elements.get(1).getSource();
    assertNotSame(firstSource, secondSource);
    assertSame(firstSource.moduleSource, secondSource.moduleSource);
  }
}
