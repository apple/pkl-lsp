/*
 * Copyright © 2026 Apple Inc. and the Pkl project authors. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.pkl.lsp

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.pkl.lsp.ast.*

/**
 * Tests that members of an object body are not in scope for "eager" expressions directly inside
 * that body: object entry keys, `for` generator iterables, `when` generator conditions, and
 * spreads.
 */
class UnqualifiedNameResolveTest : LspTestBase() {
  private fun resolve(text: String): List<PklNode> {
    createPklFile(text.trimIndent())
    return goToDefinition()
  }

  // region lexical scope

  @Test
  fun `property - entry value sees enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local foo = List(1)
          [0] = fo<caret>o.length
        }
        """
      )
    assertThat(resolved.single()).isInstanceOf(PklObjectProperty::class.java)
  }

  @Test
  fun `property - entry key does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local foo = List(1)
          [fo<caret>o.length] = 0
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `property - for iterable does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local foo = List(1)
          for (x in fo<caret>o) { x }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `property - when condition does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local foo = List(1)
          when (fo<caret>o.isEmpty) { 1 }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `property - spread does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local foo = List(1)
          ...fo<caret>o
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `property - entry key resolves to outer scope, skipping enclosing object`() {
    val resolved =
      resolve(
        """
        foo = List(1)
        res {
          local foo = List(1)
          [fo<caret>o.length] = 0
        }
        """
      )
    assertThat(resolved.single()).isInstanceOf(PklClassProperty::class.java)
  }

  @Test
  fun `property - spread in nested object sees its own enclosing members`() {
    val resolved =
      resolve(
        """
        res {
          ...new Listing { local foo = List(1); fo<caret>o }
        }
        """
      )
    assertThat(resolved.single()).isInstanceOf(PklObjectProperty::class.java)
  }

  @Test
  fun `method - entry value sees enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local function foo() = List(1)
          [0] = fo<caret>o().length
        }
        """
      )
    assertThat(resolved.single().parent).isInstanceOf(PklObjectMethod::class.java)
  }

  @Test
  fun `method - entry key does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local function foo() = List(1)
          [fo<caret>o().length] = 0
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `method - for iterable does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local function foo() = List(1)
          for (x in fo<caret>o()) { x }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `method - when condition does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local function foo() = List(1)
          when (fo<caret>o().isEmpty) { 1 }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `method - spread does not see enclosing object member`() {
    val resolved =
      resolve(
        """
        res {
          local function foo() = List(1)
          ...fo<caret>o()
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `method - entry key resolves to outer scope, skipping enclosing object`() {
    val resolved =
      resolve(
        """
        function foo() = List(1)
        res {
          local function foo() = List(1)
          [fo<caret>o().length] = 0
        }
        """
      )
    assertThat(resolved.single().parent).isInstanceOf(PklClassMethod::class.java)
  }

  @Test
  fun `method - spread in nested object sees its own enclosing members`() {
    val resolved =
      resolve(
        """
        res {
          ...new Listing { local function foo() = List(1); fo<caret>o() }
        }
        """
      )
    assertThat(resolved.single().parent).isInstanceOf(PklObjectMethod::class.java)
  }

  // endregion

  // region implicit this

  // Members of the amended type (here, `Listing`) are in scope of the object body,
  // but not of its eager expressions.

  @Test
  fun `implicit this property - entry value sees member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          [0] = le<caret>ngth
        }
        """
      )
    assertThat(resolved.single()).isInstanceOf(PklClassProperty::class.java)
  }

  @Test
  fun `implicit this property - entry key does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          [le<caret>ngth] = 0
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this property - for iterable does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          for (x in List(le<caret>ngth)) { x }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this property - when condition does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          when (le<caret>ngth == 0) { 1 }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this property - spread does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          ...List(le<caret>ngth)
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this property - eager expression resolves to member of outer this`() {
    val resolved =
      resolve(
        """
        length = 1
        res = new Listing<Int> {
          [le<caret>ngth] = 0
        }
        """
      )
    assertThat(resolved.single()).isInstanceOf(PklClassProperty::class.java)
    val node = resolved.single()
    assertThat(node.parentOfTypes(PklClass::class)).isNull()
  }

  @Test
  fun `implicit this method - entry value sees member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          [0] = to<caret>List().length
        }
        """
      )
    assertThat(resolved.single().parent).isInstanceOf(PklClassMethod::class.java)
  }

  @Test
  fun `implicit this method - entry key does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          [to<caret>List().length] = 0
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this method - for iterable does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          for (x in to<caret>List()) { x }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this method - when condition does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          when (to<caret>List().isEmpty) { 1 }
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this method - spread does not see member of amended type`() {
    val resolved =
      resolve(
        """
        res = new Listing<Int> {
          ...to<caret>List()
        }
        """
      )
    assertThat(resolved).isEmpty()
  }

  @Test
  fun `implicit this method - eager expression resolves to member of outer this`() {
    val resolved =
      resolve(
        """
        function toList() = List(1)
        res = new Listing<Int> {
          [to<caret>List().length] = 0
        }
        """
      )
    assertThat(resolved.single().parent).isInstanceOf(PklClassMethod::class.java)
    val node = resolved.single()
    assertThat(node.parentOfTypes(PklClass::class)).isNull()
  }

  // endregion
}
