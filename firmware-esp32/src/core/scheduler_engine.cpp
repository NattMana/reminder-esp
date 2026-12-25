#include "scheduler_engine.h"
#include "uuid_v5.h"

namespace grs {

void SchedulerEngine::begin(StorageManager* storage, CydAudio* audio, CydTime* timeMgr) {
    storage_ = storage;
    audio_ = audio;
    timeMgr_ = timeMgr;
    uiDirty_ = true;
}

bool SchedulerEngine::consumeUiDirtyFlag() {
    if (uiDirty_) {
        uiDirty_ = false;
        return true;
    }
    return false;
}

bool SchedulerEngine::reminderMatchesDate(const ReminderItem& r, const String& dateIso, time_t dayEpoch) {
    if (!r.enabled) return false;
    if (r.startDate.length() == 10 && dateIso < r.startDate) return false;
    if (r.endDate.length() == 10 && dateIso > r.endDate) return false;

    if (r.frequency == "ONCE") {
        return dateIso == r.startDate;
    }
    if (r.frequency == "DAILY") {
        return true;
    }
    if (r.frequency == "WEEKLY") {
        if (r.daysMask == 0) return true;
        int dow = CydTime::isoDayOfWeek(dayEpoch); // 1..7
        return (r.daysMask & (1 << dow)) != 0;
    }
    if (r.frequency == "INTERVAL_DAYS") {
        int step = r.intervalDays > 0 ? r.intervalDays : 1;
        int diff = CydTime::daysBetweenIsoDates(r.startDate, dateIso);
        return diff >= 0 && (diff % step == 0);
    }
    return true;
}

void SchedulerEngine::tick1Hz() {
    if (!storage_ || !timeMgr_ || !timeMgr_->isClockValid()) {
        return;
    }

    const time_t now = time(nullptr);
    const String todayIso = CydTime::formatIsoDate(now);
    const String yesterdayIso = CydTime::formatIsoDate(now - 86400L);

    storage_->lock();

    // 1. Daily 60-day local retention auto-purge
    if (lastPurgeDateIso_ != todayIso) {
        lastPurgeDateIso_ = todayIso;
        String cutoffIso = CydTime::formatIsoDate(now - (60L * 86400L));
        storage_->purgeOlderThan60Days(cutoffIso);
    }

    DeviceConfig cfg = storage_->loadConfig();
    bool anyNewlyTriggered = false;

    // 2. Check yesterday & today scheduled slots (handles midnight boundary & 1h grace period)
    std::vector<ReminderItem> rems = storage_->reminders();
    for (const auto& r : rems) {
        if (!r.enabled) continue;
        evaluateDayOccurrences(r, yesterdayIso, now, cfg.graceMinutes, anyNewlyTriggered);
        evaluateDayOccurrences(r, todayIso, now, cfg.graceMinutes, anyNewlyTriggered);
    }

    // 3. Check active SNOOZED wake-ups and Repeat Notification follow-up bursts
    bool occModified = false;
    bool histModified = false;
    for (const auto& r : rems) {
        if (!r.enabled) continue;
        for (const auto& occSnap : storage_->occurrences()) {
            if (occSnap.reminderId != r.id || isTerminalState(occSnap.state)) continue;

            if (occSnap.state == OccState::SNOOZED && now >= occSnap.effectiveEpoch) {
                OccurrenceRecord updated = occSnap;
                updated.state = OccState::TRIGGERED;
                updated.repeatFiredCount = 0;
                updated.actedEpoch = now;
                storage_->upsertOccurrence(updated);

                HistoryRecord hr;
                hr.occurrenceId = updated.id;
                hr.reminderTitle = r.title;
                hr.dateIso = updated.scheduledDate;
                hr.timeIso = updated.scheduledTime;
                hr.finalStatus = OccState::TRIGGERED;
                hr.actedEpoch = now;
                storage_->upsertHistory(hr);

                occModified = true;
                histModified = true;
                anyNewlyTriggered = true;
            } else if (
                occSnap.state == OccState::TRIGGERED &&
                r.repeatEnabled &&
                occSnap.repeatFiredCount < r.repeatMaxCount
            ) {
                time_t baseTs = occSnap.effectiveEpoch > occSnap.scheduledEpoch
                    ? occSnap.effectiveEpoch
                    : occSnap.scheduledEpoch;
                time_t nextRepeatTs = baseTs +
                    static_cast<time_t>(r.repeatIntervalMin) * 60L * (occSnap.repeatFiredCount + 1);
                if (now >= nextRepeatTs) {
                    OccurrenceRecord updated = occSnap;
                    updated.repeatFiredCount += 1;
                    storage_->upsertOccurrence(updated);
                    occModified = true;
                    anyNewlyTriggered = true; // Re-arms 2-minute 5s beep burst!
                }
            }
        }
    }

    if (occModified) storage_->persistOccurrences();
    if (histModified) storage_->persistHistory();

    // Check if any TRIGGERED alerts remain active; if none, ensure audio is quiet
    bool hasActiveTriggered = false;
    for (const auto& o : storage_->occurrences()) {
        if (o.state == OccState::TRIGGERED) {
            hasActiveTriggered = true;
            break;
        }
    }
    storage_->unlock();

    if (anyNewlyTriggered && audio_) {
        audio_->startAlertAcousticWindow();
        uiDirty_ = true;
    } else if (!hasActiveTriggered && audio_) {
        audio_->stopAlertAcousticWindow();
    }
}

void SchedulerEngine::evaluateDayOccurrences(
    const ReminderItem& r,
    const String& dateIso,
    time_t nowEpoch,
    uint16_t graceMin,
    bool& anyNewlyTriggered
) {
    time_t dayStart = CydTime::makeBangkokEpoch(dateIso, "00:00:00");
    if (!reminderMatchesDate(r, dateIso, dayStart)) return;

    const time_t graceSec = static_cast<time_t>(graceMin) * 60L;
    bool occChanged = false;
    bool histChanged = false;
    const std::vector<String> daySlots = r.effectiveDailyTimes();

    for (const auto& rawTime : daySlots) {
        String timeIso = rawTime.length() == 5 ? (rawTime + ":00") : rawTime;
        time_t schedEpoch = CydTime::makeBangkokEpoch(dateIso, timeIso);
        if (schedEpoch <= 0 || schedEpoch > nowEpoch) continue;

        String occId = computeOccurrenceUuidV5(r.id, dateIso, timeIso);
        const OccurrenceRecord* existing = storage_->findOccurrence(occId);
        if (existing != nullptr && existing->state != OccState::PENDING) {
            continue;
        }

        time_t overdueSec = nowEpoch - schedEpoch;
        OccurrenceRecord rec;
        rec.id = occId;
        rec.reminderId = r.id;
        rec.scheduledDate = dateIso;
        rec.scheduledTime = timeIso;
        rec.scheduledEpoch = schedEpoch;
        rec.effectiveEpoch = schedEpoch;
        rec.actedEpoch = nowEpoch;

        QueuedAction qa;
        qa.idempotencyKey = generateUuidV4();
        qa.occurrenceId = occId;
        qa.reminderId = r.id;
        qa.scheduledDate = dateIso;
        qa.scheduledTime = timeIso;
        qa.actedEpoch = nowEpoch;

        if (overdueSec <= graceSec) {
            rec.state = OccState::TRIGGERED;
            rec.isLate = (overdueSec >= 60);
            qa.actionWire = "TRIGGERED";
            anyNewlyTriggered = true;
        } else {
            // Exceeded 1-hour Grace Period -> skip alert, record MISSED
            rec.state = OccState::MISSED;
            rec.isLate = false;
            qa.actionWire = "MISSED";
            uiDirty_ = true;
        }

        storage_->upsertOccurrence(rec);
        HistoryRecord hr;
        hr.occurrenceId = occId;
        hr.reminderTitle = r.title;
        hr.dateIso = dateIso;
        hr.timeIso = timeIso;
        hr.finalStatus = rec.state;
        hr.actedEpoch = nowEpoch;
        storage_->upsertHistory(hr);
        storage_->enqueueAction(qa);

        occChanged = true;
        histChanged = true;
    }

    if (occChanged) storage_->persistOccurrences();
    if (histChanged) storage_->persistHistory();
}

void SchedulerEngine::applyUserAction(const String& occurrenceId, AlertAction action) {
    if (!storage_) return;
    const time_t now = time(nullptr);

    storage_->lock();
    OccurrenceRecord* existingPtr = storage_->findOccurrenceMutable(occurrenceId);
    if (!existingPtr) {
        storage_->unlock();
        return;
    }
    OccurrenceRecord occ = *existingPtr;
    const ReminderItem* remPtr = storage_->findReminder(occ.reminderId);
    ReminderItem remCopy;
    bool hasRem = false;
    if (remPtr) {
        remCopy = *remPtr;
        hasRem = true;
    }

    OccState target = OccState::DISMISSED;
    String actionWire = "DISMISS";
    switch (action) {
        case AlertAction::SNOOZE:
            target = OccState::SNOOZED;
            actionWire = "SNOOZE";
            break;
        case AlertAction::COMPLETE:
            target = (!hasRem || remCopy.completionTracking) ? OccState::COMPLETED : OccState::DISMISSED;
            actionWire = "COMPLETE";
            break;
        case AlertAction::DISMISS:
            target = OccState::DISMISSED;
            actionWire = "DISMISS";
            break;
        case AlertAction::DISMISS_FOR_TODAY:
            target = OccState::DISMISSED_TODAY;
            actionWire = "DISMISS_FOR_TODAY";
            break;
    }

    OccState resolved = resolveStateTransition(occ.state, target);
    if (resolved == OccState::SNOOZED && !isTerminalState(occ.state)) {
        occ.effectiveEpoch = now + 600L; // +10 minutes
        occ.snoozeCount += 1;
        occ.repeatFiredCount = 0;
    }
    occ.state = resolved;
    occ.actedEpoch = now;
    storage_->upsertOccurrence(occ);

    HistoryRecord hr;
    hr.occurrenceId = occ.id;
    hr.reminderTitle = hasRem ? remCopy.title : String("Reminder");
    hr.dateIso = occ.scheduledDate;
    hr.timeIso = occ.scheduledTime;
    hr.finalStatus = resolved;
    hr.actedEpoch = now;
    storage_->upsertHistory(hr);

    QueuedAction qa;
    qa.idempotencyKey = generateUuidV4();
    qa.occurrenceId = occ.id;
    qa.reminderId = occ.reminderId;
    qa.scheduledDate = occ.scheduledDate;
    qa.scheduledTime = occ.scheduledTime;
    qa.actionWire = actionWire;
    qa.snoozeMinutes = 10;
    qa.actedEpoch = now;
    storage_->enqueueAction(qa);

    // Expand DISMISS_FOR_TODAY locally across remaining times for today
    if (resolved == OccState::DISMISSED_TODAY && hasRem) {
        const std::vector<String> daySlots = remCopy.effectiveDailyTimes();
        for (const auto& rawT : daySlots) {
            String sibTime = rawT.length() == 5 ? (rawT + ":00") : rawT;
            if (sibTime > occ.scheduledTime) {
                String sibId = computeOccurrenceUuidV5(remCopy.id, occ.scheduledDate, sibTime);
                time_t sibEpoch = CydTime::makeBangkokEpoch(occ.scheduledDate, sibTime);
                OccurrenceRecord sibRec;
                const OccurrenceRecord* prevSib = storage_->findOccurrence(sibId);
                if (prevSib) sibRec = *prevSib;
                else {
                    sibRec.id = sibId;
                    sibRec.reminderId = remCopy.id;
                    sibRec.scheduledDate = occ.scheduledDate;
                    sibRec.scheduledTime = sibTime;
                    sibRec.scheduledEpoch = sibEpoch;
                    sibRec.effectiveEpoch = sibEpoch;
                }
                sibRec.state = resolveStateTransition(sibRec.state, OccState::DISMISSED_TODAY);
                sibRec.actedEpoch = now;
                storage_->upsertOccurrence(sibRec);

                HistoryRecord shr;
                shr.occurrenceId = sibId;
                shr.reminderTitle = remCopy.title;
                shr.dateIso = occ.scheduledDate;
                shr.timeIso = sibTime;
                shr.finalStatus = sibRec.state;
                shr.actedEpoch = now;
                storage_->upsertHistory(shr);
            }
        }
    }

    storage_->persistOccurrences();
    storage_->persistHistory();

    bool stillAlerting = false;
    for (const auto& o : storage_->occurrences()) {
        if (o.state == OccState::TRIGGERED) {
            stillAlerting = true;
            break;
        }
    }
    storage_->unlock();

    if (!stillAlerting && audio_) {
        audio_->stopAlertAcousticWindow();
    }
    uiDirty_ = true;
}

std::vector<OccurrenceRecord> SchedulerEngine::getActiveTriggeredOccurrences() {
    std::vector<OccurrenceRecord> active;
    if (!storage_) return active;
    storage_->lock();
    for (const auto& o : storage_->occurrences()) {
        if (o.state == OccState::TRIGGERED) {
            active.push_back(o);
        }
    }
    storage_->unlock();
    return active;
}

NextUpcomingInfo SchedulerEngine::computeDashboardSummary() {
    NextUpcomingInfo info;
    if (!storage_ || !timeMgr_ || !timeMgr_->isClockValid()) return info;

    time_t now = time(nullptr);
    String todayIso = CydTime::formatIsoDate(now);
    time_t todayStart = CydTime::makeBangkokEpoch(todayIso, "00:00:00");

    storage_->lock();
    time_t bestEpoch = 0;

    for (const auto& r : storage_->reminders()) {
        if (!r.enabled) continue;
        const std::vector<String> daySlots = r.effectiveDailyTimes();

        if (reminderMatchesDate(r, todayIso, todayStart)) {
            for (const auto& rawT : daySlots) {
                String tIso = rawT.length() == 5 ? (rawT + ":00") : rawT;
                info.todayTotal++;
                String occId = computeOccurrenceUuidV5(r.id, todayIso, tIso);
                const OccurrenceRecord* oc = storage_->findOccurrence(occId);
                if (oc && isTerminalState(oc->state)) {
                    info.todayDone++;
                }
            }
        }

        // Scan next 7 days for earliest upcoming pending/snoozed occurrence
        for (int d = 0; d < 7; ++d) {
            time_t dayEp = todayStart + (d * 86400L);
            String dIso = CydTime::formatIsoDate(dayEp);
            if (!reminderMatchesDate(r, dIso, dayEp)) continue;

            for (const auto& rawT : daySlots) {
                String tIso = rawT.length() == 5 ? (rawT + ":00") : rawT;
                time_t scEp = CydTime::makeBangkokEpoch(dIso, tIso);
                String occId = computeOccurrenceUuidV5(r.id, dIso, tIso);
                const OccurrenceRecord* oc = storage_->findOccurrence(occId);
                if (oc && isTerminalState(oc->state)) continue;

                time_t candidateEp = (oc && oc->state == OccState::SNOOZED) ? oc->effectiveEpoch : scEp;
                if (candidateEp >= now && (!info.valid || candidateEp < bestEpoch)) {
                    info.valid = true;
                    bestEpoch = candidateEp;
                    info.title = r.title;
                    info.timeShort = CydTime::formatTime24Short(candidateEp);
                    info.dateDisplay = CydTime::formatDisplayDate(candidateEp);
                }
            }
        }
    }
    storage_->unlock();
    return info;
}

} // namespace grs
