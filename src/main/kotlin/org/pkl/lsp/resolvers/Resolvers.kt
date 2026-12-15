/*
 * Copyright © 2024-2026 Apple Inc. and the Pkl project authors. All rights reserved.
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
package org.pkl.lsp.resolvers

import org.pkl.lsp.PklBaseModule
import org.pkl.lsp.ast.*
import org.pkl.lsp.packages.dto.PklProject
import org.pkl.lsp.type.Type
import org.pkl.lsp.type.TypeParameterBindings
import org.pkl.lsp.type.computeThisType
import org.pkl.lsp.type.inferExprTypeFromContext
import org.pkl.lsp.unescapedIdentifier

object Resolvers {
  enum class LookupMode {
    NONE,
    LEXICAL,
    IMPLICIT_THIS,
    BASE,
  }

  fun <R> resolveQualifiedTypeName(
    position: PklNode,
    moduleName: String,
    // receives elements of type PklTypeDef, PklImport, and PklTypeParameter
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): R {

    val enclosingModule = position.enclosingModule ?: return visitor.result

    for (import in enclosingModule.imports) {
      if (import.memberName == moduleName) {
        val importedModule =
          import.resolve(context) as? SimpleModuleResolutionResult ?: return visitor.result
        importedModule.resolved?.cache(context)?.visitTypes(visitor, context)
        return visitor.result
      }
    }

    return visitor.result
  }

  fun <R> resolveUnqualifiedTypeName(
    position: PklNode,
    base: PklBaseModule,
    bindings: TypeParameterBindings,
    // receives elements of type PklTypeDef, PklImport, and PklTypeParameter
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): R {
    // search type parameters of enclosing methods
    var method = position.parentOfType<PklMethod>()
    // object methods can be nested, walk until no method parent or class method
    while (method != null) {
      if (!method.methodHeader.typeParameterList.visit(mapOf(), visitor, context))
        return visitor.result
      if (method is PklClassMethod) break
      method = method.parentOfType<PklMethod>()
    }

    // search type parameters of enclosing class or type alias
    val typeDef = position.parentOfTypes(PklTypeDef::class)
    if (typeDef != null) {
      if (!typeDef.typeParameterList.visit(bindings, visitor, context)) return visitor.result
    }

    // search enclosing module
    val module = position.enclosingModule
    if (module != null) {
      for (import in module.imports) {
        // globs do not import a type
        if (import.isGlob) continue
        if (!visitor.visitIfNotNull(import.memberName, import, mapOf(), context))
          return visitor.result
      }
      for (member in module.typeDefs) {
        if (!visitor.visitIfNotNull(member.name, member, mapOf(), context)) return visitor.result
      }

      // search supermodules
      val supermodule = module.supermodule(context)
      if (supermodule != null) {
        if (!supermodule.cache(context).visitTypes(visitor, context)) return visitor.result
      }
    }

    // search pkl.base
    base.module.cache(null).visitTypes(visitor, context)
    return visitor.result
  }

  /** Note: For resolving [PklAccessExpr], use [PklAccessExpr.resolve] instead. */
  fun <R> resolveUnqualifiedAccess(
    position: PklNode,
    // optionally provide the type of `this` at [position]
    // to avoid its recomputation in case it is needed
    thisType: Type?,
    isProperty: Boolean,
    base: PklBaseModule,
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): R {

    return resolveUnqualifiedAccess(
      position,
      thisType,
      isProperty,
      true,
      base,
      bindings,
      visitor,
      context,
    )
  }

  fun <R> resolveUnqualifiedAccess(
    position: PklNode,
    // optionally provide the type of `this` at [position]
    // to avoid its recomputation in case it is needed
    thisType: Type?,
    isProperty: Boolean,
    allowClasses: Boolean,
    base: PklBaseModule,
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): R {

    return if (isProperty) {
      resolveUnqualifiedVariableAccess(
          position,
          thisType,
          base,
          bindings,
          allowClasses,
          visitor,
          context,
        )
        .first
    } else {
      resolveUnqualifiedMethodAccess(position, thisType, base, bindings, visitor, context).first
    }
  }

  fun <R> resolveUnqualifiedAccessAndLookupMode(
    position: PklNode,
    // optionally provide the type of `this` at [position]
    // to avoid its recomputation in case it is needed
    thisType: Type?,
    isProperty: Boolean,
    allowClasses: Boolean,
    base: PklBaseModule,
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): Pair<R, LookupMode> {
    return if (isProperty) {
      resolveUnqualifiedVariableAccess(
        position,
        thisType,
        base,
        bindings,
        allowClasses,
        visitor,
        context,
      )
    } else {
      resolveUnqualifiedMethodAccess(position, thisType, base, bindings, visitor, context)
    }
  }

  /** Note: For resolving [PklAccessExpr], use [PklAccessExpr.resolve] instead. */
  fun <R> resolveQualifiedAccess(
    receiverType: Type,
    isProperty: Boolean,
    base: PklBaseModule,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): R {

    receiverType.visitMembers(isProperty, allowClasses = true, base, visitor, context)
    return visitor.result
  }

  private fun PklTypeParameterList?.visit(
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<*>,
    context: PklProject?,
  ): Boolean {
    if (this == null) return true

    for (parameter in typeParameters) {
      val parameterName = parameter.identifierName!!
      if (!visitor.visit(parameterName, parameter, bindings, context)) return false
    }

    return true
  }

  private fun <R> resolveUnqualifiedVariableAccess(
    position: PklNode,
    thisType: Type?,
    base: PklBaseModule,
    bindings: TypeParameterBindings,
    allowClasses: Boolean,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): Pair<R, LookupMode> {

    var element: PklNode? = position
    var skipNextObjectBody = false

    while (element != null) {
      when (element) {
        is PklExpr -> {
          if (element is PklFunctionLiteralExpr) {
            val functionType = element.inferExprTypeFromContext(base, bindings, context)
            for (parameter in element.parameterList.elements) {
              if (
                !visitor.visitIfNotNull(
                  parameter.identifier?.text,
                  parameter,
                  functionType.bindings,
                  context,
                )
              )
                return visitor.result to LookupMode.LEXICAL
            }
          }
          when (val parent = element.parent) {
            is PklForGenerator -> {
              // members of directly enclosing object aren't in scope of iterable expression
              skipNextObjectBody = true
            }
            is PklWhenGenerator -> {
              // members of directly enclosing object aren't in scope of condition expression
              skipNextObjectBody = true
            }
            is PklObjectSpread -> {
              // members of directly enclosing object aren't in scope of spread expression
              skipNextObjectBody = true
            }
            is PklObjectEntry -> {
              // members of a directly enclosing object aren't in the scope of the key expression
              if (parent.keyExpr == element) {
                skipNextObjectBody = true
              }
            }
            is PklLetExpr -> {
              if (element == parent.bodyExpr) {
                parent.parameter.let { typedId ->
                  if (!visitor.visitIfNotNull(typedId.identifier?.text, typedId, bindings, context))
                    return visitor.result to LookupMode.LEXICAL
                }
              }
            }
            // flow typing of `if (expr) ... else ...`
            is PklIfExpr -> {
              when {
                element == parent.thenExpr -> {
                  parent.conditionExpr.let { condExpr ->
                    if (!visitSatisfiedCondition(condExpr, bindings, visitor, context))
                      return visitor.result to LookupMode.NONE
                  }
                }
                element == parent.elseExpr -> {
                  parent.conditionExpr.let { condExpr ->
                    if (!visitUnsatisfiedCondition(condExpr, bindings, visitor, context))
                      return visitor.result to LookupMode.NONE
                  }
                }
              }
            }
            // flow typing of `expr && ...`
            is PklLogicalAndExpr -> {
              if (element == parent.rightExpr) {
                if (!visitSatisfiedCondition(parent.leftExpr, bindings, visitor, context))
                  return visitor.result to LookupMode.NONE
              }
            }
            // flow typing of `expr || ...`
            is PklLogicalOrExpr -> {
              if (element == parent.rightExpr) {
                if (!visitUnsatisfiedCondition(parent.leftExpr, bindings, visitor, context))
                  return visitor.result to LookupMode.NONE
              }
            }
          }
        }
        is PklObjectBody -> {
          if (skipNextObjectBody) {
            skipNextObjectBody = false
          } else {
            for (member in element.properties) {
              if (!visitor.visitIfNotNull(member.name, member, bindings, context))
                return visitor.result to LookupMode.LEXICAL
            }
            element.parameters?.elements?.let { parameterList ->
              for (parameter in parameterList) {
                if (
                  !visitor.visitIfNotNull(parameter.identifier?.text, parameter, bindings, context)
                ) {
                  return visitor.result to LookupMode.LEXICAL
                }
              }
            }
          }

          // flow typing of `when (expr) { ... } else { ... }`
          val parent = element.parent
          if (parent is PklWhenGenerator) {
            when {
              element == parent.thenBody -> {
                parent.conditionExpr?.let { condExpr ->
                  if (!visitSatisfiedCondition(condExpr, bindings, visitor, context))
                    return visitor.result to LookupMode.NONE
                }
              }
              element == parent.elseBody -> {
                parent.conditionExpr?.let { condExpr ->
                  if (!visitUnsatisfiedCondition(condExpr, bindings, visitor, context))
                    return visitor.result to LookupMode.NONE
                }
              }
            }
          }
        }
        is PklForGenerator -> {
          for (typedId in element.parameters) {
            if (!visitor.visitIfNotNull(typedId.identifier?.text, typedId, bindings, context))
              return visitor.result to LookupMode.LEXICAL
          }
        }
        is PklMethod -> {
          element.methodHeader.parameterList?.elements?.let { parameterList ->
            for (parameter in parameterList) {
              if (
                !visitor.visitIfNotNull(parameter.identifier?.text, parameter, bindings, context)
              ) {
                return visitor.result to LookupMode.LEXICAL
              }
            }
          }
        }
        is PklClass -> {
          for (property in element.properties) {
            if (!visitor.visitIfNotNull(property.name, property, bindings, context))
              return visitor.result to LookupMode.LEXICAL
          }
        }
        is PklModule -> {
          for (import in element.imports) {
            if (!visitor.visitIfNotNull(import.memberName, import, bindings, context))
              return visitor.result to LookupMode.LEXICAL
          }
          val members = if (allowClasses) element.typeDefsAndProperties else element.properties
          for (member in members) {
            if (!visitor.visitIfNotNull(member.name, member, bindings, context))
              return visitor.result to LookupMode.LEXICAL
          }
        }
      }
      element = element.parent
    }

    // if resolve happens within base module, this is a redundant lookup, but it shouldn't hurt
    if (allowClasses) {
      if (!base.module.cache(null).visitTypeDefsAndProperties(visitor, context))
        return visitor.result to LookupMode.BASE
    } else {
      if (!base.module.cache(null).visitProperties(visitor, context))
        return visitor.result to LookupMode.BASE
    }

    val myThisType = thisType ?: position.computeThisType(base, bindings, context)
    myThisType.visitMembers(isProperty = true, allowClasses, base, visitor, context)

    return visitor.result to LookupMode.IMPLICIT_THIS
  }

  fun resolveDocCommentModuleOrThisKeyword(link: String, position: PklNode): PklTypeDefOrModule? {
    return when (link) {
      "module" -> position.enclosingModule
      "this" -> position as? PklClass ?: position.parentOfTypes(PklClass::class, PklModule::class)
      else -> null
    }
  }

  fun <R> resolveQualifiedDocCommentMemberLink(
    linkText: String,
    position: PklNode,
    isProperty: Boolean,
    base: PklBaseModule,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ) {
    val parts = linkText.split('.').map { unescapedIdentifier(it) }
    val enclosingModule = position.enclosingModule
    when (parts.size) {
      2 -> {
        // Class.property, Class.method()
        // module.Class, module.TypeAlias, module.property, module.method()
        // or "module" or "this" explicitly
        val classOrModuleName = parts[0]
        resolveDocCommentModuleOrThisKeyword(classOrModuleName, position)?.let { node ->
          visitDocCommentClassOrModuleMembersForDocComment(node, isProperty, visitor, context)
          return
        }

        val resolveResult =
          enclosingModule?.imports?.find { it.memberName == classOrModuleName }?.resolve(context)
            as? SimpleModuleResolutionResult
        resolveResult?.resolved?.let { module ->
          visitDocCommentClassOrModuleMembersForDocComment(module, isProperty, visitor, context)
          return
        }

        val typeNameVisitor = ResolveVisitors.firstElementNamed(classOrModuleName, base)
        val clazz =
          resolveUnqualifiedTypeName(position, base, mapOf(), typeNameVisitor, context) as? PklClass
            ?: return
        visitDocCommentClassOrModuleMembersForDocComment(clazz, isProperty, visitor, context)
      }
      3 -> {
        // module.Class.property, module.Class.method()
        val moduleName = parts[0]

        resolveDocCommentModuleOrThisKeyword(moduleName, position)?.let { node ->
          visitDocCommentClassOrModuleMembersForDocComment(node, isProperty, visitor, context)
          return
        }

        val className = parts[1]
        val module =
          enclosingModule?.imports?.find { it.memberName == moduleName }?.resolve(context)
            as? SimpleModuleResolutionResult ?: return
        val clazz = module.resolved?.cache(context)?.types?.get(className) as? PklClass ?: return
        visitDocCommentClassOrModuleMembersForDocComment(clazz, isProperty, visitor, context)
      }
    }
  }

  @Suppress("DuplicatedCode")
  private fun <R> visitDocCommentClassOrModuleMembersForDocComment(
    node: PklTypeDefOrModule,
    isProperty: Boolean,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ) {
    when (node) {
      is PklModule -> {
        val cache = node.cache(context)
        if (isProperty) {
          for ((name, def) in cache.typeDefsAndProperties) {
            visitor.visit(name, def, mapOf(), context)
          }
        } else {
          for ((methodName, method) in cache.methods) {
            visitor.visit(methodName, method, mapOf(), context)
          }
        }
      }
      else -> {
        node as PklClass
        val cache = node.cache(context)
        if (isProperty) {
          for ((name, property) in cache.properties) {
            visitor.visit(name, property, mapOf(), context)
          }
        } else {
          for ((name, method) in cache.methods) {
            visitor.visit(name, method, mapOf(), context)
          }
        }
      }
    }
  }

  /** Propagates flow typing information from a satisfied boolean expression. */
  fun visitSatisfiedCondition(
    expr: PklExpr,
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<*>,
    context: PklProject?,
  ): Boolean {
    if (visitor !is FlowTypingResolveVisitor<*>) return true

    return when (expr) {
      // foo is Bar
      is PklTypeTestExpr -> {
        val leftExpr = expr.expr
        val type = expr.type ?: return true
        if (leftExpr is PklUnqualifiedAccessExpr && leftExpr.isPropertyAccess) {
          visitor.visitHasType(leftExpr.memberNameText, type, bindings, false, context)
        } else if (leftExpr is PklThisExpr) {
          visitor.visitHasType(leftExpr.text, type, bindings, false, context)
        } else true
      }
      // foo != null, null != foo
      is PklEqualityExpr -> {
        val leftExpr = expr.leftExpr
        val rightExpr = expr.rightExpr
        if (expr.operator.type == TokenType.NOT_EQUAL) {
          if (
            leftExpr is PklUnqualifiedAccessExpr &&
              leftExpr.isPropertyAccess &&
              expr.rightExpr is PklNullLiteralExpr
          ) {
            visitor.visitEqualsConstant(leftExpr.memberNameText, null, true, context)
          } else if (
            rightExpr is PklUnqualifiedAccessExpr &&
              rightExpr.isPropertyAccess &&
              expr.leftExpr is PklNullLiteralExpr
          ) {
            visitor.visitEqualsConstant(rightExpr.memberNameText, null, true, context)
          } else true
        } else true
      }
      // leftExpr && rightExpr
      is PklLogicalAndExpr -> {
        // Go right to left, effectively treating `rightExpr` as inner scope.
        // This has the following effect on type resolution
        // (note that `is` terminates resolution):
        // foo is Foo && foo is Bar -> Bar
        // foo is Foo? && foo != null -> Foo
        // foo != null && foo is Foo? -> Foo?
        // This should be good enough for now.
        // As long Pkl doesn't have interface types,
        // there is no good reason to write `foo is Foo && foo is Bar`,
        // and use cases for `foo != null && foo is Foo?`
        // (or `if (foo != null) if (foo is Foo?)`) are limited.
        val rightExpr = expr.rightExpr
        (visitSatisfiedCondition(rightExpr, bindings, visitor, context)) &&
          visitSatisfiedCondition(expr.leftExpr, bindings, visitor, context)
      }
      is PklLogicalNotExpr -> {
        val childExpr = expr.expr
        visitUnsatisfiedCondition(childExpr, bindings, visitor, context)
      }
      is PklParenthesizedExpr -> {
        val childExpr = expr.expr
        childExpr == null || visitSatisfiedCondition(childExpr, bindings, visitor, context)
      }
      else -> true
    }
  }

  /** Propagates flow typing information from an unsatisfied boolean expression. */
  private fun visitUnsatisfiedCondition(
    expr: PklExpr,
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<*>,
    context: PklProject?,
  ): Boolean {
    if (visitor !is FlowTypingResolveVisitor<*>) return true

    return when (expr) {
      // foo is Bar -negated-> !(foo is Bar)
      is PklTypeTestExpr -> {
        val leftExpr = expr.expr
        val type = expr.type ?: return true
        if (leftExpr is PklUnqualifiedAccessExpr && leftExpr.isPropertyAccess) {
          visitor.visitHasType(leftExpr.memberNameText, type, bindings, true, context)
        } else if (leftExpr is PklThisExpr) {
          visitor.visitHasType(leftExpr.text, type, bindings, true, context)
        } else true
      }
      // foo == null -negated-> foo != null
      // null == foo -negated-> null != foo
      is PklEqualityExpr -> {
        val leftExpr = expr.leftExpr
        val rightExpr = expr.rightExpr
        if (expr.operator.type == TokenType.EQUAL) {
          if (
            leftExpr is PklUnqualifiedAccessExpr &&
              leftExpr.isPropertyAccess &&
              expr.rightExpr is PklNullLiteralExpr
          ) {
            visitor.visitEqualsConstant(leftExpr.memberNameText, null, true, context)
          } else if (
            rightExpr is PklUnqualifiedAccessExpr &&
              rightExpr.isPropertyAccess &&
              expr.leftExpr is PklNullLiteralExpr
          ) {
            visitor.visitEqualsConstant(rightExpr.memberNameText, null, true, context)
          } else true
        } else true
      }
      // leftExpr || rightExpr -negated-> !leftExpr && !rightExpr
      is PklLogicalOrExpr -> {
        val rightExpr = expr.rightExpr
        (visitUnsatisfiedCondition(rightExpr, bindings, visitor, context)) &&
          visitUnsatisfiedCondition(expr.leftExpr, bindings, visitor, context)
      }
      // !expr -negated-> expr
      is PklLogicalNotExpr -> {
        val childExpr = expr.expr
        visitSatisfiedCondition(childExpr, bindings, visitor, context)
      }
      // (expr) -negated-> !expr
      is PklParenthesizedExpr -> {
        val childExpr = expr.expr
        childExpr == null || visitUnsatisfiedCondition(childExpr, bindings, visitor, context)
      }
      else -> true
    }
  }

  private fun <R> resolveUnqualifiedMethodAccess(
    position: PklNode,
    thisType: Type?,
    base: PklBaseModule,
    bindings: TypeParameterBindings,
    visitor: ResolveVisitor<R>,
    context: PklProject?,
  ): Pair<R, LookupMode> {

    var element: PklNode? = position
    var skipNextObjectBody = false

    while (element != null) {
      when (element) {
        is PklExpr -> {
          when (val parent = element.parent) {
            is PklForGenerator -> {
              // members of directly enclosing object aren't in scope of iterable expression
              skipNextObjectBody = true
            }
            is PklWhenGenerator -> {
              // members of directly enclosing object aren't in scope of condition expression
              skipNextObjectBody = true
            }
            is PklObjectSpread -> {
              // members of directly enclosing object aren't in scope of spread expression
              skipNextObjectBody = true
            }
            is PklObjectEntry -> {
              // members of a directly enclosing object aren't in the scope of the key expression
              if (parent.keyExpr == element) {
                skipNextObjectBody = true
              }
            }
          }
        }
        is PklObjectBody -> {
          if (skipNextObjectBody) {
            skipNextObjectBody = false
          } else {
            for (member in element.methods) {
              if (!visitor.visitIfNotNull(member.name, member, bindings, context))
                return visitor.result to LookupMode.LEXICAL
            }
          }
        }
        is PklClass -> {
          for (method in element.methods) {
            if (!visitor.visitIfNotNull(method.name, method, bindings, context))
              return visitor.result to LookupMode.LEXICAL
          }
        }
        is PklModule -> {
          for (method in element.methods) {
            if (!visitor.visitIfNotNull(method.name, method, bindings, context))
              return visitor.result to LookupMode.LEXICAL
          }
        }
      }
      element = element.parent
    }

    // if resolve happens within base module, this is a redundant lookup, but it shouldn't hurt
    if (!base.module.cache(context).visitMethods(visitor, context))
      return visitor.result to LookupMode.BASE

    val myThisType = thisType ?: position.computeThisType(base, bindings, context)
    myThisType.visitMembers(isProperty = false, allowClasses = true, base, visitor, context)

    return visitor.result to LookupMode.IMPLICIT_THIS
  }
}
