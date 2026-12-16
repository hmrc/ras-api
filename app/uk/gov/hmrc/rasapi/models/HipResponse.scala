/*
 * Copyright 2026 HM Revenue & Customs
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

package uk.gov.hmrc.rasapi.models

import play.api.libs.json.*

case class HipErrorResource(code: String, reason: String)

object HipErrorResource {
  given hipErrorResourceFormat: OFormat[HipErrorResource] = Json.format[HipErrorResource]
}

case class HipErrorResponse(failures: Seq[HipErrorResource])

object HipErrorResponse {
  given hipErrorResponseFormat: OFormat[HipErrorResponse] = Json.format[HipErrorResponse]
}

case class HipFailureResource(`type`: String, reason: String)

object HipFailureResource {
  given hipHoDErrorResourceFormat: OFormat[HipFailureResource] = Json.format[HipFailureResource]
}

case class HipFailure(failures: Seq[HipFailureResource])

object HipFailure {
  given hipFailureFormat: OFormat[HipFailure] = Json.format[HipFailure]
}

case class HipFailureResponse(origin: String = "HIP", response: HipFailure) {
  require(origin == "HIP", s"[HipResponse][HipHoDFailureResponse] Origin of ($origin) does not match with  HIP Failure")
}

object HipFailureResponse {
  given hipFailureResponseFormat: OFormat[HipFailureResponse] = Json.format[HipFailureResponse]
}

type HoDFailureResource = HipErrorResource
case class HoDFailure(failures: Seq[HoDFailureResource])

object HoDFailure {
  given hoDFailureFormat: OFormat[HoDFailure] = Json.format[HoDFailure]
}

case class HoDFailureResponse(origin: String = "HoD", response: HoDFailure) {
  require(origin == "HoD", s"[HipResponse][HipHoDFailureResponse] Origin of ($origin) does not match with  HoD Failure")
}

object HoDFailureResponse {
  given hipFailureResponseFormat: OFormat[HoDFailureResponse] = Json.format[HoDFailureResponse]
}

case class HipHoDFailureResponse(origin: String, response: Either[HoDFailure, HipFailure]) {

  private def originMatch: Boolean = (origin, response.isRight) match {
    case ("HIP", true)  => true
    case ("HoD", false) => true
    case _              => false
  }

  require(
    originMatch,
    s"[HipResponse][HipHoDFailureResponse] Origin of ($origin) does not match with ${
        if (response.isRight) "HIP" else "HoD"
      } Failure"
  )

}

object HipHoDFailureResponse {

  implicit def eitherFormat[A, B](implicit formatA: Format[A], formatB: Format[B]): Format[Either[A, B]] = Format(
    Reads { json =>
      formatB.reads(json).map(Right(_)) orElse formatA.reads(json).map(Left(_))
    },
    Writes {
      case Left(a) => formatA.writes(a); case Right(b) => formatB.writes(b)
    }
  )

  given HipHoDFailureResponseFormat: OFormat[HipHoDFailureResponse] = Json.format[HipHoDFailureResponse]
}

type Hip400Response = HipHoDFailureResponse
type Hip403Response = HipErrorResponse
type Hip409Response = HipErrorResource
type Hip422Response = HipErrorResponse
type Hip503Response = HipFailureResponse
