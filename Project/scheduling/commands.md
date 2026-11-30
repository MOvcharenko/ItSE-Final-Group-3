# How to run the app

Commands for running and testing on your own machine. Run everything from `Project/scheduling`.


You need JDK 21 or newer (`java -version`). 

## Start the app

```powershell
.\mvnw.cmd spring-boot:run
```

```sh
./mvnw spring-boot:run
```

It's ready when the log says `Started SchedulingApplication`. To stop it, press `Ctrl+C` in that terminal.

Open `http://localhost:8080/` and pick one of the three test accounts: Maya Brooks (Scheduler), L. Bianchi (Instructor) or Jordan Ellis (Student). There are no passwords. **Switch account** returns to the picker. Data is kept in `./data` across restarts; delete that folder to start over.

This is the `local` profile, the default for `spring-boot:run`. The same test accounts work from a terminal with the API commands below. The `dev` profile is the same with an in-memory database, which restarting empties:

```powershell
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=dev'
```

```sh
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

### Option: sign in with usernames and passwords

Accounts and passwords are not part of this module: they belong to the Core Platform, which `Project/account-service` plays. Start it first, in its own terminal, then this app with the `accounts` profile:

```powershell
cd ..\account-service; .\mvnw.cmd spring-boot:run          # terminal 1, port 9000
cd ..\scheduling; .\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=accounts'   # terminal 2, port 8081
```

```sh
cd ../account-service && ./mvnw spring-boot:run          # terminal 1, port 9000
cd ../scheduling && ./mvnw spring-boot:run -Dspring-boot.run.profiles=accounts   # terminal 2, port 8081
```

The `accounts` profile runs on port **8081**, so the default profile (the test-account picker) can stay running on 8080 next to it, for example to show both in a demo. Both open the same database in `./data`, so they show the same timetable.

Open `http://localhost:8081/`; it sends you to the account service's sign-in form:

| Username | Password | Role |
|---|---|---|
| `m.brooks` | `Scheduler#2026` | Scheduler (CS, MATH), and account administrator |
| `l.bianchi` | `Instructor#2026` | Instructor |
| `j.ellis` | `Student#2026` | Student |

These are demo passwords. **Account** in the sidebar opens the account service, where you change your password; Maya can also create, reset and disable accounts there. An instructor or scheduler created there can be assigned to sections straight away, without signing in first: the instructor list and schedule import read the account service's staff list (`GET http://localhost:9000/api/staff`, which this app calls with its own client, `scheduling.directory.*`). Disabled accounts and students are not listed. If the account service is not running, the sign-in page says it cannot be reached.

Check that it's running, from a second terminal:

```powershell
curl.exe http://localhost:8081/actuator/health
```

You should see `"status":"UP"`.

- **To use the web UI,** open `http://localhost:8080/` in a browser and sign in as Maya Brooks, the Scheduler. The app starts empty: add subjects and rooms under **Catalog**, then a term and its sections under **Timetable**, and publish the term so that the other accounts can see it.
- **Tokens stop working when the app restarts,** so get a new one. In the dev profile the database is in memory too, so restarting also deletes all data.

### Option: connect to Core Platform

The `core` profile enables ticket exchange and token introspection. Supply these variables to the Scheduling process.

| Variable | Value |
| --- | --- |
| `SCHEDULING_CORE_API_URL` | Core backend URL reachable from the Scheduling server |
| `SCHEDULING_CORE_PORTAL_URL` | Core portal URL reachable from the browser |
| `SCHEDULING_MODULE_KEY` | Server-only key registered for Scheduling in Core |
| `SCHEDULING_CORE_ACCOUNT_URL` | Optional browser URL for account management |
| `SPRING_DATASOURCE_URL` | Scheduling database JDBC URL |
| `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` | Scheduling database credentials |

From `Project/scheduling`, run `.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=core"` on Windows or `./mvnw spring-boot:run -Dspring-boot.run.profiles=core` on macOS or Linux. Scheduling listens on port `8081` by default. Register `/signin-callback.html` on that browser origin as the Core module callback. The liveness endpoint is `GET /health`.

Core tickets are currently unbound to the browser. Use the profile for local integration while the teams agree on browser binding and confirm the portal launch route. Register `http://localhost:8081/signin-callback.html` for local testing with the default port. Exclude callback query strings from any proxy or server access logs. Scheduling sends global logout through Core's backend, then opens the portal's `/login` page.

Core's `Faculty` and `Student` roles map to instructor and student. A Core administrator or staff account needs `scheduling.manage` or `scheduling.schedule` to become a scheduler. Both names are accepted until Core confirms which one it ships. Scheduler edits also require a matching `department` from introspection. Use the same department text in the Scheduling catalog and Core. The Core staff directory is disabled by default while its endpoint is pending. Signed-in staff profiles use the Core user ID as their display name until Core supplies names.

Use a separate Scheduling database for the integration demo until the teams agree which existing records and user IDs to carry over.

### Run Scheduling and PostgreSQL with Docker Compose

From `Project/scheduling`, copy `.env.compose.example` to `.env.compose` and set `SCHEDULING_DB_PASSWORD` and the Core-provided `SCHEDULING_MODULE_KEY`. Start the services with Docker Compose.

```sh
docker compose --env-file .env.compose up --build --wait --wait-timeout 240
```

Scheduling listens at `http://localhost:8081` by default. PostgreSQL stays on the Compose network and stores data in the `scheduling-data` volume. Flyway initializes the database at startup. The default backend URL uses `host.docker.internal:8000` for Core running on the Docker Desktop host. Set `SCHEDULING_CORE_API_URL` to the backend's service name when it joins the shared Compose network. Keep `SCHEDULING_CORE_PORTAL_URL` browser-accessible. [Docker Compose startup order](https://docs.docker.com/compose/how-tos/startup-order/)

This Compose setup uses the `core` profile and the registered callback at `http://localhost:8081/signin-callback.html`. For a local demo with test accounts, run the `dev` profile with its in-memory database as shown earlier. Set `SCHEDULING_CORE_STAFF_ENABLED=true` after the Core staff endpoint and response have been verified.

### Core reporting endpoint

Send `GET /reports?period=<term-id>` with a Scheduling bearer token that maps to `SCHEDULER`. The term ID comes from Scheduling's `GET /api/terms`. Both draft and published terms can be reported. A missing or blank period returns `400` and an unknown term returns `404`.

```json
{
  "rows": [
    {"metric": "section_count", "value": 12},
    {"metric": "placed_section_count", "value": 10},
    {"metric": "rooms_used", "value": 4},
    {"metric": "weekly_scheduled_room_minutes", "value": 950}
  ]
}
```

A placed section has a room assigned. The weekly room minutes sum the durations of its recurring meetings. One-off meetings are excluded, and overlapping sections contribute their minutes separately. The response contains aggregate counts only.

## Sign in

These test accounts exist in the `local`, `dev` and `test` profiles:

| `userId` | Account | Role |
|---|---|---|
| `U01` | Maya Brooks | Scheduler (CS, MATH) |
| `U02` | L. Bianchi | Instructor |
| `U03` | Jordan Ellis | Student |

Get a token. Change `U01` to sign in as someone else:

```powershell
$base = "http://localhost:8080"
$token = (Invoke-RestMethod -Method Post -Uri "$base/dev/token" -ContentType "application/json" -Body '{"userId":"U01"}').accessToken
$auth = @{ Authorization = "Bearer $token" }
```

```sh
BASE=http://localhost:8080
TOKEN=$(curl -s -X POST $BASE/dev/token -H 'Content-Type: application/json' -d '{"userId":"U01"}' | sed -E 's/.*"accessToken":"([^"]+)".*/\1/')
```

## Try the API

These use `$base`, `$auth` and `$token` from above, so run them in the same terminal.

Add a room, then list the rooms:

```powershell
Invoke-RestMethod -Method Post -Uri "$base/api/rooms" -Headers $auth -ContentType "application/json" -Body '{"name":"Founders 110","building":"Founders","capacity":60,"roomType":"LECTURE_HALL"}'
Invoke-RestMethod -Uri "$base/api/rooms" -Headers $auth
```

```sh
curl -X POST $BASE/api/rooms -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"name":"Founders 110","building":"Founders","capacity":60,"roomType":"LECTURE_HALL"}'
curl $BASE/api/rooms -H "Authorization: Bearer $TOKEN"
```

Download a CSV template, then upload your filled-in file:

```powershell
curl.exe "$base/api/import/templates/rooms" -H "Authorization: Bearer $token" -o rooms.csv
curl.exe -X POST "$base/api/import/rooms" -H "Authorization: Bearer $token" -F "file=@rooms.csv"
```

The import types are `rooms`, `equipment`, `subject-list` and `ready-made-schedule`. A ready-made schedule needs its rooms, subjects and term to exist first, so import or create those before it.

The full list of endpoints is in [README.md](README.md).

## Look at the database

While the app is running, open `http://localhost:8080/h2-console` and log in with:

| Field | Value |
|---|---|
| JDBC URL | `jdbc:h2:mem:scheduling;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH` |
| User name | `sa` |
| Password | leave empty |

## Run the tests

| What | PowerShell |
|---|---|
| Everything (run this before you push) | `.\mvnw.cmd verify` |
| Unit tests only | `.\mvnw.cmd test` |
| One unit test class | `.\mvnw.cmd test '-Dtest=CatalogServiceImplTest'` |
| One integration test class | `.\mvnw.cmd verify '-Dit.test=NoticeApiIT' '-Dtest=NoSuchTest' '-Dsurefire.failIfNoSpecifiedTests=false'` |
| One integration test method | Same as above, with `'-Dit.test=NoticeApiIT#slowSis'` |

On Git Bash, macOS and Linux, use `./mvnw` and leave out the single quotes.

Test reports are in `target/surefire-reports` (unit) and `target/failsafe-reports` (integration).

## If something goes wrong

**`Port 8080 was already in use`:** another program has the port. See which one before you stop anything, because it may be something you need:

```powershell
Get-Process -Id (Get-NetTCPConnection -LocalPort 8080 -State Listen).OwningProcess
```

Or leave it running and start the app on another port, then use that port in `$base`:

```powershell
.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=dev' '-Dspring-boot.run.arguments=--server.port=8081'
```

**Every URL gives 404, even `/actuator/health`:** that's probably a different program on that port. Our app answers 401 for anything without a token, except the web UI's files and the health check.

**`http://localhost:8080/` gives a 401:** the app was started before the web UI was added. Restart it.

**`Set spring.security.oauth2.resourceserver.jwt.issuer-uri`:** you started the app without the `dev` profile. Add it as shown in [Start the app](#start-the-app).

**401 on an API call:** the token is missing, or the app has restarted since you got it, or it's over 8 hours old. Get a new one.

**403 on an API call:** this account's role isn't allowed to do that. Try another account from the table.

**A `-D` option fails with an "unknown lifecycle phase" error in PowerShell:** PowerShell split it in two. Put single quotes around it, as in the commands above.


##Start Plaything

1. Start the app
Open a terminal in Project/scheduling, run this and leave it open:


.\mvnw.cmd spring-boot:run '-Dspring-boot.run.profiles=dev' '-Dspring-boot.run.arguments=--server.port=8081'
Wait for Started SchedulingApplication.

2. Add a helper
Paste this into a second terminal. It lets you send commands as any user: U01 is the scheduler, U02 the instructor and U03 the student.


$base = "http://localhost:8081"
function api($method, $path, $user, $body) {
  $token = (Invoke-RestMethod -Method Post -Uri "$base/dev/token" -ContentType "application/json" -Body "{`"userId`":`"$user`"}").accessToken
  $req = @{ Method = $method; Uri = "$base$path"; Headers = @{ Authorization = "Bearer $token" } }
  if ($body) { $req.ContentType = "application/json"; $req.Body = $body }
  try { Invoke-RestMethod @req } catch {
    $reader = New-Object System.IO.StreamReader($_.Exception.Response.GetResponseStream())
    "REFUSED ($([int]$_.Exception.Response.StatusCode)): " + $reader.ReadToEnd()
  }
}
3. Build a timetable as the scheduler
This creates a room, a course and a term, then places a Monday 09:00 class:


$room = api POST /api/rooms U01 '{"name":"Founders 110","building":"Founders","capacity":60,"roomType":"LECTURE_HALL"}'
$subject = api POST /api/subjects U01 '{"courseCode":"MATH 210","title":"Calculus","creditHours":3,"defaultRoomType":"LECTURE_HALL","department":"MATH"}'
$term = api POST /api/terms U01 '{"name":"Fall 2030","startDate":"2030-09-02","endDate":"2030-12-20"}'
api POST "/api/terms/$($term.id)/sections" U01 "{`"subjectId`":`"$($subject.id)`",`"roomId`":`"$($room.id)`",`"instructorIds`":[`"U02`"],`"meetings`":[{`"pattern`":`"WEEKLY`",`"day`":`"MONDAY`",`"start`":`"09:00`",`"end`":`"09:50`"}]}"
4. Publish it and see the student's view
The first calendar command shows nothing, because students can't see Drafts. After publishing, the class appears:


(api GET "/api/calendar?scope=WEEK&date=2030-09-02" U03).events
api POST "/api/terms/$($term.id)/publish" U01
(api GET "/api/calendar?scope=WEEK&date=2030-09-02" U03).events | Select-Object courseCode, date, start, end, roomName | Format-Table
5. Try to book the room during the class
The approval is refused with a 409: "Founders 110 has a class scheduled…"


$clash = api POST /api/bookings U02 "{`"resourceType`":`"ROOM`",`"resourceId`":`"$($room.id)`",`"start`":`"2030-09-02T09:00:00`",`"end`":`"2030-09-02T09:30:00`",`"purpose`":`"Review session`"}"
api POST "/api/bookings/$($clash.id)/approve" U01
6. Book a free time and check the notice
This one shows APPROVED, and the instructor gets a notice:


$free = api POST /api/bookings U02 "{`"resourceType`":`"ROOM`",`"resourceId`":`"$($room.id)`",`"start`":`"2030-09-02T14:00:00`",`"end`":`"2030-09-02T15:00:00`",`"purpose`":`"Review session`"}"
(api POST "/api/bookings/$($free.id)/approve" U01).status
(api GET /api/notices U02) | Select-Object event, message | Format-List
7. Try a few more things

# A student isn't allowed to add a room: REFUSED (403)
api POST /api/rooms U03 '{"name":"Nope","building":"X","capacity":1,"roomType":"LAB"}'

# Room search: nothing during the class, and Founders 110 on Tuesday
(api GET "/api/search/rooms?start=2030-09-02T09:00:00&end=2030-09-02T09:30:00" U02).name
(api GET "/api/search/rooms?start=2030-09-03T09:00:00&end=2030-09-03T09:30:00" U02).name

# The instructor's calendar as .ics text
api GET "/api/calendar.ics?date=2030-09-02" U02
Good to know
Starting over: press Ctrl+C in the first terminal and start the app again, which wipes all data. Repeating step 3 without restarting gets refused as duplicates, and you'd also need to redo step 2 if you opened a new terminal.
Strange characters: the notice shows something like 14:00a??15:00 instead of a dash. That looks like Windows PowerShell misreading the character rather than an app bug, since curl showed the dash correctly earlier.
Ideas to try: book outside the term's dates, or use your own room names and times. You can also change U02 to U03 in a booking, or put the end time before the start time, to see how the app refuses it.
Conflicts: two classes in the same room at the same time are both saved, because a Draft may hold conflicts, but they are flagged, and publishing then asks for confirmation first. Use the Conflicts screen in the browser to view, filter, reassign, or dismiss them, or query via API: `(api GET "/api/terms/$($term.id)/conflicts" U01) | Select-Object type, severity, resolutionState, explanation | Format-List`. Bookings are the exception for now: approving or cancelling one doesn't update the list until a section changes or you re-scan with `api POST "/api/terms/$($term.id)/rescan" U01`.

Check it's running: open http://localhost:8081/actuator/health in your browser. It should show "status":"UP".

See it in the browser: open http://localhost:8081/ and pick an account. Everything you built above appears there, and the Scheduler can also add to it. For this data, choose Fall 2030 if it isn't already selected. The database viewer is at http://localhost:8081/h2-console.

### Option: shared database (cross-device testing)

Point at the team's hosted Supabase dev project so multiple devices and developers see the same data.



```sh
cp .env.example .env           # one time; fill in the password in .env from outsides
./mvnw spring-boot:run -Dspring-boot.run.profiles=shared
