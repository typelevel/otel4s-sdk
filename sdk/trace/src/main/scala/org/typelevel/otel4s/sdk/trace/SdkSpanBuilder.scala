/*
 * Copyright 2023 Typelevel
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.typelevel.otel4s
package sdk
package trace

import cats.effect.Ref
import cats.effect.Resource
import cats.effect.Temporal
import cats.effect.syntax.monadCancel._
import cats.syntax.flatMap._
import cats.syntax.foldable._
import cats.syntax.functor._
import org.typelevel.otel4s.sdk.common.Diagnostic
import org.typelevel.otel4s.sdk.common.InstrumentationScope
import org.typelevel.otel4s.sdk.context.Context
import org.typelevel.otel4s.sdk.data.LimitedData
import org.typelevel.otel4s.sdk.trace.data.LinkData
import org.typelevel.otel4s.sdk.trace.samplers.SamplingResult
import org.typelevel.otel4s.trace.Span
import org.typelevel.otel4s.trace.SpanBuilder
import org.typelevel.otel4s.trace.SpanContext
import org.typelevel.otel4s.trace.SpanFinalizer
import org.typelevel.otel4s.trace.SpanHandle
import org.typelevel.otel4s.trace.SpanKind
import org.typelevel.otel4s.trace.SpanOps
import org.typelevel.otel4s.trace.TraceFlags
import org.typelevel.otel4s.trace.TraceScope
import org.typelevel.otel4s.trace.TraceState
import org.typelevel.otel4s.trace.meta.InstrumentMeta
import scodec.bits.ByteVector

import scala.collection.immutable.Queue
import scala.concurrent.duration.FiniteDuration

private final case class SdkSpanBuilder[F[_]: Temporal: Diagnostic] private (
    name: String,
    scopeInfo: InstrumentationScope,
    tracerSharedState: TracerSharedState[F],
    scope: TraceScope[F, Context],
    stateModifiers: Queue[SpanBuilder.State => SpanBuilder.State]
) extends SpanBuilder.Unsealed[F] {
  import SpanBuilder.Parent

  def meta: InstrumentMeta[F] = tracerSharedState.meta

  def modifyState(f: SpanBuilder.State => SpanBuilder.State): SpanBuilder[F] =
    copy(stateModifiers = this.stateModifiers :+ f)

  def build: SpanOps[F] = new SpanOps.Unsealed[F] {
    def startUnmanaged: F[Span[F]] =
      start(mkState).map(backend => Span.fromBackend(backend))

    def startUnmanagedHandle: F[SpanHandle[F]] =
      startHandle

    def resource: Resource[F, SpanOps.Res[F]] =
      Resource
        .makeCase(startHandle)((handle, ec) => handle.complete(ec))
        .map(handle => SpanOps.Res(handle.span, handle.trace))

    def use[A](f: Span[F] => F[A]): F[A] =
      resource.use(res => res.trace(f(res.span)))

    def use_ : F[Unit] =
      use(_ => Temporal[F].unit)
  }

  private def startHandle: F[SpanHandle[F]] =
    Temporal[F].uncancelable { _ =>
      scope.current.flatMap {
        case current if current.forall(_.isValid) =>
          val state = mkState
          for {
            completionStarted <- Ref.of[F, Boolean](false)
            backend <- start(state)
            trace <- scope.childScope(backend.context)
          } yield {
            def finish(exitCase: Resource.ExitCase, timestamp: Option[FiniteDuration]): F[Unit] =
              Temporal[F].uncancelable { _ =>
                completionStarted.getAndSet(true).flatMap {
                  case true  => Temporal[F].unit
                  case false =>
                    trace {
                      state.finalizationStrategy
                        .lift(exitCase)
                        .foldMapM(SpanFinalizer.run(backend, _))
                        .guarantee(timestamp.fold(backend.end)(backend.end))
                    }
                }
              }

            SpanHandle(Span.fromBackend(backend), trace, finish)
          }

        case _ => Temporal[F].pure(SpanHandle.noop[F])
      }
    }

  private def start(state: SpanBuilder.State): F[Span.Backend[F]] = {
    val idGenerator = tracerSharedState.idGenerator
    val spanKind = state.spanKind.getOrElse(SpanKind.Internal)

    val attributes = LimitedData
      .attributes(
        tracerSharedState.spanLimits.maxNumberOfAttributes,
        tracerSharedState.spanLimits.maxAttributeValueLength
      )
      .appendAll(state.attributes)

    val links = {
      val linkAttributeLimits = LimitedData.attributes(
        tracerSharedState.spanLimits.maxNumberOfAttributesPerLink,
        tracerSharedState.spanLimits.maxAttributeValueLength
      )

      val links = state.links.map { case (ctx, attributes) =>
        LinkData(ctx, linkAttributeLimits.appendAll(attributes))
      }

      LimitedData
        .vector[LinkData](tracerSharedState.spanLimits.maxNumberOfLinks)
        .appendAll(links)
    }

    def genTraceId(parent: Option[SpanContext]): F[ByteVector] =
      parent
        .filter(_.isValid)
        .fold(idGenerator.generateTraceId)(ctx => Temporal[F].pure(ctx.traceId))

    def sample(parent: Option[SpanContext], traceId: ByteVector): F[SamplingResult] =
      tracerSharedState.sampler.shouldSample(
        parentContext = parent,
        traceId = traceId,
        name = name,
        spanKind = spanKind,
        attributes = attributes.elements,
        parentLinks = links.elements
      )

    for {
      parentSpanContext <- chooseParentSpanContext(state)
      spanId <- idGenerator.generateSpanId
      traceId <- genTraceId(parentSpanContext)

      samplingResult <- sample(parentSpanContext, traceId)
      backend <- {
        val samplingDecision = samplingResult.decision

        val traceFlags = {
          val isTraceIdRandom = parentSpanContext
            .filter(_.isValid)
            .fold(tracerSharedState.idGenerator.generatesRandomTraceId)(_.traceFlags.isTraceIdRandom)

          TraceFlags.Default
            .withRandomTraceId(isTraceIdRandom)
            .withSampled(samplingDecision.isSampled)
        }

        val traceState =
          parentSpanContext.fold(TraceState.empty) { ctx =>
            samplingResult.traceStateUpdater.update(ctx.traceState)
          }

        val spanContext =
          createSpanContext(traceId, spanId, traceFlags, traceState)

        if (!samplingDecision.isRecording) {
          Temporal[F].pure(Span.Backend.propagating(Span.Meta.enabled, spanContext))
        } else {
          SdkSpanBackend
            .start[F](
              context = spanContext,
              name = name,
              scopeInfo = scopeInfo,
              resource = tracerSharedState.resource,
              kind = spanKind,
              parentContext = parentSpanContext,
              spanLimits = tracerSharedState.spanLimits,
              processor = tracerSharedState.spanProcessor,
              spanStorage = tracerSharedState.spanStorage,
              attributes = attributes.appendAll(samplingResult.attributes),
              links = links,
              userStartTimestamp = state.startTimestamp
            )
            .widen
        }
      }
    } yield backend
  }

  private def chooseParentSpanContext(state: SpanBuilder.State): F[Option[SpanContext]] =
    state.parent match {
      case Parent.Root             => Temporal[F].pure(None)
      case Parent.Propagate        => scope.current
      case Parent.Explicit(parent) => Temporal[F].pure(Some(parent))
    }

  private def createSpanContext(
      traceId: ByteVector,
      spanId: ByteVector,
      flags: TraceFlags,
      state: TraceState
  ): SpanContext =
    if (tracerSharedState.idGenerator.canSkipIdValidation) {
      SpanContext.createInternal(
        traceId,
        spanId,
        flags,
        state,
        remote = false,
        isValid = true
      )
    } else {
      SpanContext(traceId, spanId, flags, state, remote = false)
    }

  private[sdk] def mkState: SpanBuilder.State =
    stateModifiers.foldLeft(SpanBuilder.State.init)((s, f) => f(s))

}

private object SdkSpanBuilder {

  def apply[F[_]: Temporal: Diagnostic](
      name: String,
      scopeInfo: InstrumentationScope,
      tracerSharedState: TracerSharedState[F],
      scope: TraceScope[F, Context]
  ): SdkSpanBuilder[F] =
    SdkSpanBuilder(
      name,
      scopeInfo,
      tracerSharedState,
      scope,
      Queue.empty
    )

}
