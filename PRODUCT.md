# Product

## Register

product

## Users

- **Scheduler** (primary): builds each term's timetable for a faculty, about 300 sections, 40 rooms and 80 instructors per term. Works at a laptop or large monitor for long sessions: placing sections, fixing conflicts, keeping the room and equipment catalog current, approving bookings, then publishing.
- **Instructor**: checks their own teaching and calendar, declares availability (unavailable / preferred times), requests rooms or equipment. Occasional, short visits.
- **Student**: read-only; looks up their own published calendar. Occasional, short visits.

All roles mainly use a desktop browser. Phone layouts must stay usable for reading, but building a timetable is a desktop job.

## Product Purpose

An academic scheduling system for one faculty: term planning, section scheduling on a week grid, conflict detection and review (room, instructor, equipment, availability clashes), room and equipment catalog, booking requests, CSV import, utilisation insights and calendar export. Success is a scheduler producing a conflict-free published term quickly and confidently, and everyone else finding their schedule at a glance.

## Brand Personality

Calm, dense, efficient. Like Google Calendar or Linear: lots of information on screen, little decoration, fast to scan. The interface stays quiet so the schedule data is what stands out. Plain, direct wording that names things the way a university does (term, section, room, instructor).

## Anti-references

- Busy SaaS dashboards: hero metrics, decorative charts, cards for everything.
- Marketing-style whitespace in working screens: large paddings that push data below the fold.
- Glassmorphism, gradients and motion used as decoration.
- Modals for things that could be inline.

## Design Principles

1. **The data is the interface.** At 300 sections, every screen must stay scannable: filter, group, collapse and search before scrolling.
2. **Density with hierarchy.** Compact by default, but the next decision (a conflict, an empty room field, a draft term) stands out clearly.
3. **Progressive disclosure.** Show the summary; details, rarely used controls and long lists collapse until asked for.
4. **Stay in context.** Edit, fix and confirm close to where the problem is seen; avoid sending the user to another screen or a modal when inline works.
5. **Safe by default.** Destructive or far-reaching actions (publish, delete, weekend classes, changes to a published term) are clearly signalled and confirmed.

## Accessibility & Inclusion

- WCAG 2.1 AA: contrast, full keyboard use (every drag has a form alternative), visible focus, labelled controls.
- Respect reduced-motion preferences; motion is never required to understand state.
- Never rely on colour alone (conflicts, draft/published, availability also carry text or a symbol).
