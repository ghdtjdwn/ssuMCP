package com.ssuai.domain.saint.connector

import com.ssuai.domain.saint.dto.ChapelAbsenceApplication
import com.ssuai.domain.saint.dto.ChapelAttendanceEntry
import com.ssuai.domain.saint.dto.ChapelInfo
import com.ssuai.domain.saint.dto.CourseScheduleEntry
import com.ssuai.domain.saint.dto.CourseGrade
import com.ssuai.domain.saint.dto.GpaSummary
import com.ssuai.domain.saint.dto.GraduationRequirementItem
import com.ssuai.domain.saint.dto.GraduationStatus
import com.ssuai.domain.saint.dto.GradesResponse
import com.ssuai.domain.saint.dto.MeetingSlot
import com.ssuai.domain.saint.dto.ScheduleResponse
import com.ssuai.domain.saint.dto.ScholarshipEntry
import com.ssuai.domain.saint.dto.TermGpa
import com.ssuai.domain.saint.dto.TermSchedule
import com.ssuai.global.observability.LogText
import dev.eatsteak.rusaint.ffi.ChapelApplicationBuilder
import dev.eatsteak.rusaint.ffi.CourseGradesApplicationBuilder
import dev.eatsteak.rusaint.ffi.GraduationRequirementsApplicationBuilder
import dev.eatsteak.rusaint.ffi.PersonalCourseScheduleApplicationBuilder
import dev.eatsteak.rusaint.ffi.RusaintException
import dev.eatsteak.rusaint.ffi.ScholarshipsApplicationBuilder
import dev.eatsteak.rusaint.ffi.StudentInformationApplicationBuilder
import dev.eatsteak.rusaint.ffi.USaintSession
import dev.eatsteak.rusaint.ffi.USaintSessionBuilder
import dev.eatsteak.rusaint.model.ChapelAbsenceRequest
import dev.eatsteak.rusaint.model.ChapelAttendance
import dev.eatsteak.rusaint.model.ChapelInformation
import dev.eatsteak.rusaint.model.ClassGrade
import dev.eatsteak.rusaint.model.ClassScore
import dev.eatsteak.rusaint.model.CourseScheduleInformation
import dev.eatsteak.rusaint.model.CourseType
import dev.eatsteak.rusaint.model.GradeSummary
import dev.eatsteak.rusaint.model.GraduationRequirement
import dev.eatsteak.rusaint.model.SemesterGrade
import dev.eatsteak.rusaint.model.SemesterType
import dev.eatsteak.rusaint.model.Scholarship
import dev.eatsteak.rusaint.model.Weekday
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
@Component
class RusaintUniFfiClient : RusaintClient {

    override fun warmUp() {
        // Force the UniFFI native library to load and verify its function checksums
        // now, at boot. Constructing a session builder is the cheapest way to touch
        // the FFI without any network I/O (it allocates and frees a native handle).
        //
        // Why this exists: the first FFI call in a fresh JVM pays a one-time cost —
        // dlopen of librusaint_ffi.so plus UniFFI's contract-version + per-method
        // checksum verification. Stacked on top of the cold SAP WebDynpro handshake
        // inside withToken(), that latency intermittently blew past the handshake
        // window and consumed the ONE-SHOT SmartID token, so the first login failed
        // and only the (now-warm) retry succeeded. withToken() can't be retried with
        // the same one-shot token, so we remove the cold cost from the request path
        // entirely by warming at startup (TROUBLESHOOTING 2026-07-04, ADR 0076).
        runCatching {
            USaintSessionBuilder().useAuto { /* native handle alloc + free, no network */ }
        }.onFailure {
            log.warn("rusaint FFI warmup skipped: {} {}", it.javaClass.simpleName, it.message)
        }
    }

    override fun authenticateWithToken(studentId: String, ssoToken: String): RusaintAuthenticatedSession =
        withClientError("rusaint token authentication failed") {
            require(studentId.isNotBlank()) { "studentId is required" }
            require(ssoToken.isNotBlank()) { "ssoToken is required" }

            blocking(CALL_TIMEOUT_MS) {
                USaintSessionBuilder().useAuto { builder ->
                    builder.withToken(studentId.trim(), ssoToken).useAuto { session ->
                        // Reaching here means withToken() exchanged the one-shot SmartID token.
                        // Any failure past this point is in student-info fetch, not token auth.
                        log.debug("rusaint withToken exchanged; fetching student info")
                        val info = withRetry(3, "student-info general()") {
                            StudentInformationApplicationBuilder().useAuto { appBuilder ->
                                appBuilder.build(session).useAuto { app -> app.general() }
                            }
                        }
                        RusaintAuthenticatedSession(
                            info.studentNumber.toString(),
                            info.name.ifBlank { studentId.trim() },
                            firstNonBlank(info.major, info.department),
                            null,
                            session.toJson(),
                        )
                    }
                }
            }
        }

    override fun fetchSchedule(studentId: String, sessionJson: String): ScheduleResponse =
        fetchSchedule(studentId, sessionJson, null, null)

    override fun fetchSchedule(
        studentId: String,
        sessionJson: String,
        year: Int?,
        term: Int?,
    ): ScheduleResponse = fetchScheduleWithSession(studentId, sessionJson, year, term).value()

    override fun fetchScheduleWithSession(
        studentId: String,
        sessionJson: String,
        year: Int?,
        term: Int?,
    ): RusaintSessionResult<ScheduleResponse> =
        withClientError("rusaint schedule fetch failed") {
            require((year == null) == (term == null)) { "schedule year and term must be provided together" }
            require(year == null || year > 0) { "schedule year must be positive" }

            withSessionState(sessionJson) { session ->
                    PersonalCourseScheduleApplicationBuilder().useAuto { builder ->
                        builder.build(session).useAuto { app ->
                            val selected = app.getSelectedSemester()
                            val requestedYear = year?.toUInt() ?: selected.year
                            // Vacation semesters (SUMMER/WINTER) have no timetable.
                            // When no explicit term is requested, fall back to the
                            // immediately preceding regular semester so the student
                            // gets their most recent actual timetable instead of an error.
                            val requestedSemester = when {
                                term != null -> semesterType(term)!!
                                selected.semester == SemesterType.SUMMER -> SemesterType.ONE
                                selected.semester == SemesterType.WINTER -> SemesterType.TWO
                                else -> selected.semester
                            }
                            val responseYear = requestedYear.toInt()
                            val responseTerm = termNumber(requestedSemester)
                            // No timetable for the student in that term is an answer (no classes), not a failure.
                            val schedule = try {
                                app.schedule(requestedYear, requestedSemester).schedule
                            } catch (exception: RusaintException.General) {
                                if (!isNoScheduleInformation(exception.message)) throw exception
                                emptyMap()
                            }
                            ScheduleResponse(
                                enrollmentYear(studentId),
                                responseYear,
                                responseTerm,
                                listOf(TermSchedule(responseYear, responseTerm, mapSchedule(schedule))),
                            )
                        }
                    }
            }
        }

    override fun fetchGrades(studentId: String, sessionJson: String): GradesResponse =
        fetchGradesWithSession(studentId, sessionJson).value()

    override fun fetchGradesWithSession(
        studentId: String,
        sessionJson: String,
    ): RusaintSessionResult<GradesResponse> =
        withClientError("rusaint grades fetch failed") {
            withSessionState(sessionJson) { session ->
                    CourseGradesApplicationBuilder().useAuto { builder ->
                        builder.build(session).useAuto { app ->
                            val courseType = CourseType.BACHELOR
                            val sourceHistory = app.semesters(courseType)
                            val history = sourceHistory.map(::mapTermGpa)
                            val details = linkedMapOf<String, List<CourseGrade>>()
                            sourceHistory.zip(history).forEach { (source, term) ->
                                val rows = app.classes(
                                    courseType,
                                    source.year,
                                    source.semester,
                                    false,
                                ).map(::mapCourseGrade)
                                if (rows.isNotEmpty()) {
                                    details[term.termKey()] = rows
                                }
                            }
                            GradesResponse(
                                history,
                                mapSummary(app.recordedSummary(courseType)),
                                mapSummary(app.certificatedSummary(courseType)),
                                details,
                            )
                        }
                    }
            }
        }

    override fun fetchChapelInfo(studentId: String, sessionJson: String): ChapelInfo =
        fetchChapelInfo(studentId, sessionJson, null, null)

    override fun fetchChapelInfo(
        studentId: String,
        sessionJson: String,
        year: Int?,
        semester: String?,
    ): ChapelInfo = fetchChapelInfoWithSession(
        studentId, sessionJson, year, semester,
    ).value()

    override fun fetchChapelInfoWithSession(
        studentId: String,
        sessionJson: String,
        year: Int?,
        semester: String?,
    ): RusaintSessionResult<ChapelInfo> =
        withClientError("rusaint chapel fetch failed") {
            require(year == null || year > 0) { "chapel year must be positive" }

            withSessionState(sessionJson) { session ->
                    ChapelApplicationBuilder().useAuto { builder ->
                        builder.build(session).useAuto { app ->
                            val selected = app.getSelectedSemester()
                            val requestedYear = year?.toUInt() ?: selected.year
                            // Apply the same vacation-semester fallback as the schedule connector:
                            // chapel data only exists for regular semesters.
                            val requestedSemester = when {
                                semester != null -> semesterType(semester) ?: selected.semester
                                selected.semester == SemesterType.SUMMER -> SemesterType.ONE
                                selected.semester == SemesterType.WINTER -> SemesterType.TWO
                                else -> selected.semester
                            }
                            try {
                                mapChapelInfo(app.information(requestedYear, requestedSemester))
                            } catch (exception: RusaintException.General) {
                                if (!isNoChapelRecord(exception.message)) throw exception
                                ChapelInfo.notAvailable(requestedYear.toInt(), termLabel(requestedSemester))
                            }
                        }
                    }
            }
        }

    override fun countChapelPassedSemesters(studentId: String, sessionJson: String, entryYear: Int): Int =
        countChapelPassedSemestersWithSession(studentId, sessionJson, entryYear).value()

    override fun countChapelPassedSemestersWithSession(
        studentId: String,
        sessionJson: String,
        entryYear: Int,
    ): RusaintSessionResult<Int> =
        withClientError("rusaint chapel history count failed") {
            withSessionState(sessionJson) { session ->
                    // Use the grades application (ZCMB3W0017) instead of the per-semester chapel
                    // page (ZCMW3681). ChapelApplication.lookup() is a same-semester refresh,
                    // not a previous-semester navigator, so the old approach never iterated.
                    // CourseGradesApplication.semesters() returns the full cumulative history in
                    // one call — no navigation required. Chapel appears as a 0.5-credit P/F course
                    // in the regular transcript. Match by course code (isChapelCourse) because
                    // the course name varies by year: "CHAPEL" (2022) vs "비전채플" (2025).
                    CourseGradesApplicationBuilder().useAuto { builder ->
                        builder.build(session).useAuto { app ->
                            val courseType = CourseType.BACHELOR
                            app.semesters(courseType).sumOf { term ->
                                app.classes(courseType, term.year, term.semester, false)
                                    .count { c -> isChapelCourse(c.code, c.className) && c.score == ClassScore.Pass }
                            }
                        }
                    }
            }
        }

    override fun fetchGraduationRequirements(studentId: String, sessionJson: String): GraduationStatus =
        fetchGraduationRequirementsWithSession(studentId, sessionJson).value()

    override fun fetchGraduationRequirementsWithSession(
        studentId: String,
        sessionJson: String,
    ): RusaintSessionResult<GraduationStatus> =
        withClientError("rusaint graduation requirements fetch failed") {
            withSessionState(sessionJson) { session ->
                    GraduationRequirementsApplicationBuilder().useAuto { builder ->
                        builder.build(session).useAuto { app ->
                            val requirements = app.requirements()
                            val student = app.studentInfo()
                            GraduationStatus(
                                requirements.isGraduatable,
                                student.name,
                                student.department,
                                student.grade.toInt(),
                                student.completedPoints,
                                student.graduationPoints,
                                requirements.requirements.values
                                    .map(::mapGraduationRequirement)
                                    .sortedBy { it.name() },
                            )
                        }
                    }
            }
        }

    override fun fetchScholarships(studentId: String, sessionJson: String): List<ScholarshipEntry> =
        fetchScholarshipsWithSession(studentId, sessionJson).value()

    override fun fetchScholarshipsWithSession(
        studentId: String,
        sessionJson: String,
    ): RusaintSessionResult<List<ScholarshipEntry>> =
        withClientError("rusaint scholarships fetch failed") {
            withSessionState(sessionJson) { session ->
                    ScholarshipsApplicationBuilder().useAuto { builder ->
                        builder.build(session).useAuto { app ->
                            app.scholarships().map(::mapScholarship)
                        }
                    }
            }
        }

    private fun <T> withSessionState(
        sessionJson: String,
        operation: suspend (USaintSession) -> T,
    ): RusaintSessionResult<T> = blocking(CALL_TIMEOUT_MS) {
        sessionFromJson(sessionJson).useAuto { session ->
            val value = operation(session)
            RusaintSessionResult(value, session.toJson())
        }
    }

    private fun sessionFromJson(sessionJson: String): USaintSession =
        USaintSessionBuilder().useAuto { builder -> builder.fromJson(sessionJson) }

    private fun mapChapelInfo(info: ChapelInformation): ChapelInfo =
        ChapelInfo(
            info.year.toInt(),
            termLabel(info.semester),
            info.generalInformation.chapelTime,
            info.generalInformation.chapelRoom,
            info.generalInformation.seatNumber.takeIf { it.isNotBlank() },
            null,
            info.generalInformation.absenceTime.toInt(),
            info.generalInformation.result,
            info.attendances.map(::mapChapelAttendance),
            info.absenceRequests.map(::mapChapelAbsenceApplication),
        )

    private fun mapChapelAttendance(attendance: ChapelAttendance): ChapelAttendanceEntry =
        ChapelAttendanceEntry(
            attendance.classDate,
            attendance.title,
            attendance.instructor,
            attendance.attendance,
        )

    private fun mapChapelAbsenceApplication(request: ChapelAbsenceRequest): ChapelAbsenceApplication =
        ChapelAbsenceApplication(
            request.absenceDetail,
            request.absenceStart,
            request.absenceEnd,
            request.absenceReasonKr,
            request.status,
        )

    private fun mapGraduationRequirement(requirement: GraduationRequirement): GraduationRequirementItem {
        val required = requirement.requirement?.toFloat()
        val completed = if (required == null) null else requirement.calculation ?: 0f
        val difference = if (required == null) null else requirement.difference ?: completed!! - required
        val remaining = difference?.let { if (it < 0f) -it else 0f }
        return GraduationRequirementItem(
            requirement.name,
            requirement.category,
            required,
            completed,
            remaining,
            requirement.result,
        )
    }

    private fun mapScholarship(scholarship: Scholarship): ScholarshipEntry =
        ScholarshipEntry(
            scholarship.year.toInt(),
            termLabel(scholarship.semester),
            scholarship.name,
            scholarship.receivedAmount.toLong(),
            scholarship.receiveType,
            scholarship.status,
        )

    private fun mapSchedule(schedule: Map<Weekday, List<CourseScheduleInformation>>): List<CourseScheduleEntry> {
        val grouped = linkedMapOf<Pair<String, String>, MutableList<MeetingSlot>>()
        schedule.entries
            .sortedBy { dayNumber(it.key) }
            .forEach { (day, entries) ->
                entries
                    .sortedWith(compareBy<CourseScheduleInformation> {
                        periodFromTimeRange(it.time) ?: Int.MAX_VALUE
                    }
                        .thenBy { it.time }
                        .thenBy { it.name }
                        .thenBy { it.professor })
                    .forEach { entry ->
                        grouped.getOrPut(entry.name to entry.professor) { mutableListOf() }
                            .add(
                                MeetingSlot(
                                    dayNumber(day),
                                    dayLabel(day),
                                    periodFromTimeRange(entry.time),
                                    entry.time,
                                    entry.classroom,
                                ),
                            )
                    }
            }

        return grouped.map { (key, meetings) ->
            // SAP/WebDynpro merged cells can surface the same logical meeting more than once.
            // Java-record equality covers day, time, room and mapped period while the grouping
            // key covers course/professor, preserving the first stable upstream occurrence.
            CourseScheduleEntry(key.first, key.second, meetings.distinct())
        }
    }

    private fun mapSummary(summary: GradeSummary): GpaSummary =
        GpaSummary(
            summary.attemptedCredits.toDouble(),
            summary.earnedCredits.toDouble(),
            summary.gradePointsSum.toDouble(),
            summary.gradePointsAverage.toDouble(),
            summary.arithmeticMean.toDouble(),
            summary.pfEarnedCredits.toDouble(),
        )

    private fun mapTermGpa(grade: SemesterGrade): TermGpa =
        TermGpa(
            grade.year.toInt(),
            termLabel(grade.semester),
            grade.attemptedCredits.toDouble(),
            grade.earnedCredits.toDouble(),
            grade.pfEarnedCredits.toDouble(),
            grade.gradePointsAverage.toDouble().takeIf {
                grade.earnedCredits.toDouble() - grade.pfEarnedCredits.toDouble() > 0.0
            },
            grade.gradePointsSum.toDouble(),
            grade.arithmeticMean.toDouble(),
            rank(grade.semesterRank.first.toInt(), grade.semesterRank.second.toInt()),
            rank(grade.generalRank.first.toInt(), grade.generalRank.second.toInt()),
            grade.academicProbation,
            grade.consult,
            grade.flunked,
        )

    private fun mapCourseGrade(grade: ClassGrade): CourseGrade =
        CourseGrade(
            score(grade.score),
            grade.rank,
            grade.className,
            grade.code,
            grade.gradePoints.toDouble(),
            grade.professor,
            "",
        )

    private fun score(score: ClassScore): String =
        when (score) {
            ClassScore.Pass -> "P"
            ClassScore.Failed -> "F"
            ClassScore.Empty -> ""
            is ClassScore.Score -> score.v1.toString()
        }

    private fun termLabel(semester: SemesterType): String =
        when (semester) {
            SemesterType.ONE -> "1학기"
            SemesterType.SUMMER -> "여름학기"
            SemesterType.TWO -> "2학기"
            SemesterType.WINTER -> "겨울학기"
        }

    private fun termNumber(semester: SemesterType): Int =
        when (semester) {
            SemesterType.ONE -> 1
            SemesterType.SUMMER -> 2
            SemesterType.TWO -> 3
            SemesterType.WINTER -> 4
        }

    private fun semesterType(semester: String?): SemesterType? =
        when (semester?.trim()?.lowercase()) {
            null, "" -> null
            "1", "1학기", "one" -> SemesterType.ONE
            "여름학기", "summer" -> SemesterType.SUMMER
            "2", "2학기", "two" -> SemesterType.TWO
            "겨울학기", "winter" -> SemesterType.WINTER
            else -> throw IllegalArgumentException("unsupported semester: $semester")
        }

    private fun semesterType(term: Int?): SemesterType? =
        when (term) {
            null -> null
            1 -> SemesterType.ONE
            2 -> SemesterType.SUMMER
            3 -> SemesterType.TWO
            4 -> SemesterType.WINTER
            else -> throw IllegalArgumentException("unsupported term: $term")
        }

    private fun dayNumber(day: Weekday): Int =
        when (day) {
            Weekday.MON -> 1
            Weekday.TUE -> 2
            Weekday.WED -> 3
            Weekday.THU -> 4
            Weekday.FRI -> 5
            Weekday.SAT -> 6
            Weekday.SUN -> 7
        }

    private fun dayLabel(day: Weekday): String =
        when (day) {
            Weekday.MON -> "월"
            Weekday.TUE -> "화"
            Weekday.WED -> "수"
            Weekday.THU -> "목"
            Weekday.FRI -> "금"
            Weekday.SAT -> "토"
            Weekday.SUN -> "일"
        }

    private fun periodFromTimeRange(timeRange: String): Int? {
        val start = TIME_START_PATTERN.find(timeRange)?.value ?: return null
        return when (start) {
            // 08:00 and other custom starts are not canonical numbered SSU periods.
            "08:00" -> null
            "09:00" -> 1
            "10:00" -> 2
            "10:30" -> 3
            "12:00" -> 4
            "13:30" -> 5
            "14:00" -> 6
            "15:00" -> 7
            "16:00" -> 8
            "16:30" -> 9
            "18:00" -> 10
            else -> null
        }
    }

    private fun enrollmentYear(studentId: String): Int =
        studentId.take(4).toIntOrNull() ?: 0

    private fun rank(first: Int, second: Int): String =
        if (first == 0 && second == 0) "" else "$first/$second"

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }

    private inline fun <T> withRetry(maxAttempts: Int, label: String, action: () -> T): T {
        var attempt = 0
        while (true) {
            val result = runCatching { action() }
            if (result.isSuccess) return result.getOrThrow()
            val ex = result.exceptionOrNull()!!
            attempt++
            if (attempt >= maxAttempts) {
                log.warn(
                    "rusaint {} failed after {} attempts: {}",
                    label, maxAttempts, ex.javaClass.simpleName,
                )
                throw ex
            }
            val delayMs = 200L * (1L shl (attempt - 1))
            log.warn(
                "rusaint {} attempt {}/{} failed ({}); retrying in {}ms",
                label, attempt, maxAttempts, ex.javaClass.simpleName, delayMs,
            )
            Thread.sleep(delayMs)
        }
    }

    private inline fun <T> withClientError(
        message: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (exception: RusaintClientException) {
            throw exception
        } catch (exception: Exception) {
            log.warn(
                "rusaint client error — {}: {} {}",
                message, exception.javaClass.simpleName, LogText.oneLine(exception.message, 200),
            )
            throw RusaintClientException(message, exception)
        }


    private inline fun <T : AutoCloseable, R> T.useAuto(block: (T) -> R): R =
        try {
            block(this)
        } finally {
            close()
        }

    companion object {
        private val log = LoggerFactory.getLogger(RusaintUniFfiClient::class.java)
        private val TIME_START_PATTERN = Regex("""\d{2}:\d{2}""")

        // SSU chapel course code (학수번호). Stable across naming changes:
        // "CHAPEL" (2022 cohort) → "비전채플" (2025 cohort) — verified via get_my_grades 2026-06-20.
        internal const val CHAPEL_COURSE_CODE = "21501015"

        /**
         * Longest one u-SAINT operation may take. rusaint sets no limit of its own, so a hung call
         * would hold a request thread and a call place until the process restarts. The slowest
         * successful production read so far took 59 s (115 reads, 2026-12-15).
         */
        internal const val CALL_TIMEOUT_MS = 90_000L

        /** Ends with TimeoutCancellationException, which the failure classifier reports as unavailable. */
        internal fun <T> blocking(timeoutMs: Long, block: suspend () -> T): T =
            runBlocking { withTimeout(timeoutMs) { block() } }

        /**
         * rusaint ChapelApplication.information() answers a semester without a chapel record for the
         * student with ElementError::NoSuchContent { "General Chapel Information", "No data provided" },
         * which the flat FFI error carries only as message text.
         */
        internal fun isNoChapelRecord(message: String?): Boolean =
            message != null && message.contains("General Chapel Information") && message.contains("No data provided")

        /** rusaint ApplicationError::NoScheduleInformation: the student has no timetable in that term. */
        internal fun isNoScheduleInformation(message: String?): Boolean =
            message != null && message.contains("No schedule information provided")

        /**
         * Returns true if the given transcript row is a chapel course.
         *
         * Matches by course code first (catalog-level, stable across renames),
         * then falls back to Korean/English name patterns as insurance.
         * Extracted as a pure function so it can be unit-tested without a live
         * rusaint session — the matching logic that silently failed three times
         * previously now has direct CI coverage.
         */
        internal fun isChapelCourse(code: String, className: String): Boolean =
            code == CHAPEL_COURSE_CODE ||
                className.contains("채플") ||
                className.uppercase().contains("CHAPEL")
    }
}
