/*
 * Copyright 2026 Open Health Stack Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.ohs.fhir.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.datetime.TimeZone

/**
 * Tests that need a time zone with daylight saving time, which the web targets cannot look up by
 * name.
 */
class UtilDesktopTest {

  @Test
  fun toTimeZoneString_shouldUseOffsetOfTimeZoneAtTheInstant_inDaylightSavingTime() {
    assertEquals(
      "2026-07-01T08:00:00-04:00",
      Instant.parse("2026-07-01T12:00:00Z").toTimeZoneString(TimeZone.of("America/New_York")),
    )
  }

  @Test
  fun toTimeZoneString_shouldUseOffsetOfTimeZoneAtTheInstant_inStandardTime() {
    assertEquals(
      "2026-01-15T07:00:00-05:00",
      Instant.parse("2026-01-15T12:00:00Z").toTimeZoneString(TimeZone.of("America/New_York")),
    )
  }

  @Test
  fun toTimeZoneString_shouldWriteAnOffsetWithSecondsInWholeMinutes() {
    assertEquals(
      "1969-12-31T23:16:00-00:44",
      Instant.parse("1970-01-01T00:00:00Z").toTimeZoneString(TimeZone.of("Africa/Monrovia")),
    )
  }
}
