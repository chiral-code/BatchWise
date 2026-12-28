# Sync protocol (v1)

Sync is how several phones, and agents working through the server, share one
household. It's **optional**. With no server configured, the app is the
single source of truth on that device.

## Model

The server's audit log *is* the sync feed. Every applied write is one
numbered event:

```jsonc
{ "seq": 42, "id": "…", "at": "2026-10-20T10:00:00Z", "actorName": "phone", "deviceId": "ande-phone",
  "summary": "Plan dinner", "changes": [ { "kind": "upsert_plan_entry", "entry": { … } } ] }
```

- `seq` increases by exactly one per event and never repeats.
- `changes` are the same `Change` objects used for proposals and undo
  (`core/.../state/Changes.kt`, shared by the app and the server), in their
  whole-record form (`Change.wholeRecords`): upserts and deletes of a
  recipe, a plan entry, an inventory item, a person and so on. A targeted
  change a device pushed ("use one can") comes back as the item it made. So
  applying an event on a device is just applying its changes in order, and
  applying one twice does no harm. Older app versions only ever see change
  kinds they know: the batch changes (`start_process`, `log_process`,
  `advance_process`, `finish_process`, `discard_process`) arrive as item
  upserts and deletes. Versions that don't know an item's `process` field
  push items back without it, and the server keeps the process.
  `set_recipe_pairings` and `set_recipe_prep` arrive as the recipe's upsert
  the same way. Drinks on the plan are new kinds every app needs to know:
  `upsert_planned_drink`, `delete_planned_drink` and `set_drink_count`.
- Undo is a normal event, the inverse changes. Devices don't need to know
  about undo.

## Device algorithm

**First sync.** `GET /api/sync/snapshot` returns `{ seq, library, data }`.
Replace local state with it and store `seq` as `lastSeq`.

**Pull.** Repeat `GET /api/sync/changes?after=<lastSeq>&limit=200` until
`events` is empty. Apply each event's changes, then set
`lastSeq = event.seq`. Apply in one local transaction per event.

**Local edits.** Apply them locally right away (the app works offline). Also
append them to an outbox as batches:

```jsonc
{ "summary": "Plan dinner", "at": "<device clock, ISO-8601 UTC>", "changes": [ … ] }
```

**Push.** `POST /api/sync/push`:

```jsonc
{ "deviceId": "ande-phone", "baseSeq": <lastSeq at the time of the edits>, "batches": [ … ] }
```

The response is `{ applied: [seq…], conflicts: [ … ], lastSeq }`. Clear the
pushed batches from the outbox, then **pull**. The device's own events come
back in the feed and re-apply idempotently, because changes are whole-record
upserts.

Changes the server didn't apply, because it has something newer, come back in the conflict's `restore`: the server's
version of every record they touched. The device applies it, so it doesn't keep parts of an edit nobody else will ever
see. It also notes its own edits that something from the server was written over, and applies those again when their
events come by. Own events that are exactly what was sent, with nothing written over them, are skipped.
`HouseholdSimulationTest` checks all this with made-up households, dropped answers and edits mid-sync.

Order on each sync: push the outbox, then pull. Do it on app start, after
local edits (debounced), each time the app comes into view (unless one ran in the
last minute), and on a periodic WorkManager job. One sync runs at a time in the app.

### A push whose answer gets lost

Each batch in the outbox has an id, made up once on the device. A push says which of them each sent batch is made of
(several small ones with the same summary go as one):

```jsonc
{ "summary": "Use a can", "at": "…", "changes": [ … 3 changes … ],
  "parts": [ { "id": "4f…", "changes": 1 }, { "id": "a0…", "changes": 2 } ] }
```

The server keeps the ids with the event (`batchIds` in `audit.jsonl`, also after a rotation). When an id comes again, its
changes are left out, and a batch with nothing else in it is answered with the event it became the first time. So a phone
that never heard back can send the push again and nothing counts twice. Batches without `parts`, from older apps, are
applied each time they come. An older server ignores `parts`.

### A backup restored in the app

Restoring a backup file in BatchWise ([SERVER.md](SERVER.md#backups)) is one ordinary change on the server, so phones
receive it like any other and nothing below applies. A phone sends what it still has waiting before it asks for a restore,
so its own edits don't land on top of it. Edits waiting on other phones are sent when those phones next sync, after the restore.

### A server's data folder restored from a backup, or replaced

`GET /api/sync/head?after=<lastSeq>` also returns `firstId` and `afterId`, the ids of the server's first event and of the
event numbered `after`. The phone keeps the ids it knows for the same two and compares them at the start of every sync:

| What it finds | What it means | What the phone does |
| --- | --- | --- |
| `lastSeq` isn't behind the phone's, and `afterId` is the event the phone has | Nothing changed | Syncs as usual |
| Otherwise, with the same `firstId` | The server was restored from a backup | Asks `POST /api/sync/known` which of its batches the server still has, pushes the ones it lost, then takes a fresh snapshot |
| `lastSeq` is 0 | The server has no history | Copies its whole household to the server |
| Otherwise | It's another server | Pulls that server's whole feed on top of what it has. What only this phone has stays on this phone |

A phone can only send back its own changes. After a restore, sync **every** phone once, so each returns what it made since
the backup. What assistants or the browser changed after the backup is only on the phones until then, and is gone once
they've synced. The sync screen says when any of this happened. An older server sends no ids, so the phone only notices
when the server is behind it.

## Change kinds a device doesn't know

A server (or a phone a version ahead) can add a change kind at any time, and a phone on an older build must not
stall on it. The app reads changes with `ChangeJson.module` (`core/.../state/ChangeJson.kt`, used by `AppJson`):
a `kind` it has never heard of decodes as `Change.Unknown`, which keeps the whole original object.

- **Pull.** An unknown change is logged (`BatchWise.Sync`), left out of what is applied, and counted. The changes around it
  still apply, the event still counts as seen and `lastSeq` moves past it. The sync report says "N change(s) from a newer
  version of BatchWise were skipped (kinds)", so the sync screen shows what to update for.
- **Outbox.** A stored batch holding an unknown kind is still read, and goes out as it was stored (same kind, same fields).
  Nothing queued on the phone is dropped, rewritten or sent twice. If the server doesn't know that kind either, it refuses
  the push with HTTP 400, and the same happens when the phone is ahead of the server and sends a kind of its own the server
  hasn't got. The phone sends the push again in halves until it finds the batches at fault. Those stay queued (unmarked, so
  they go out in a later sync once the server is updated), with any later batch that touches the same records behind them.
  Everything else goes out, the pull still runs, and the sync report says how many are waiting.
- A held batch goes out with the `baseSeq` the phone was at when it was first held, so the server still compares it with
  what others changed while it waited.
- Only an unknown *kind* is tolerated. A known kind with a missing or invalid field still fails, since that is a mistake
  rather than a newer version.
- The server does not use `ChangeJson`: a phone that pushes a kind the server can't read gets an error, so nothing is
  silently thrown away on that side.

The server and the app share one `Change` class, so within a build they cannot disagree. They disagree when a phone runs an
older build than the server. `ChangeJsonTest` keeps the list of kinds written down: adding or renaming a kind fails it
until the list is updated, which is the moment to check the phone side (`Store.narrowSnapshot`) and bump the app's version.

## Recipe photos

The snapshot's `data.recipeImages` maps a recipe id to the SHA-256 of its photo,
and `set_recipe_image` changes in the feed move it. Only the hash syncs. The
photo bytes are fetched and uploaded over `/api/images` (see
[SERVER.md](SERVER.md#recipe-photos)).

A phone whose `lastSeq` is already past a `set_recipe_image` event (for example
one that ran a build that ignored it) never sees that event again. It checks
with `GET /api/sync/photos`, which returns `{ seq, recipeImages }`, the same map
as the snapshot's without the household, and downloads what differs.

### Getting every photo onto a phone

Pointers arrive through the feed (or the snapshot, or `GET /api/sync/photos`), the bytes by `GET /api/images/{sha256}`. A
server back-fill can point thousands of recipes at photos in one change set (one event of several thousand changes), so
the download is built for that:

- Each distinct photo is fetched once however many recipes share it, six at a time.
- A recipe counts as done only while its downloaded file is really on the phone. If the file is gone, it is fetched again.
- One sync spends about 45 seconds on photos (the background worker about 4 minutes) and stops with "N to go". The worker
  schedules itself again a minute later until nothing is left. The Photos line on the sync screen shows
  "Downloading photos: 120 of 4,600" while it works.
- At least every six hours, and on "Check photos now", the phone also asks the server which photos it has, in case the
  feed went past photo changes it ignored.

### Photos that only one phone has

A photo is shared only when two things happen: its bytes are on the server (`PUT /api/images/{sha256}`) and a
`set_recipe_image` change points the recipe at it. A phone that picks or takes a recipe photo, imports recipes with
pictures from another app's export, adds a chat photo or imports a web page or recipe file keeps the file in its own
images folder (named `<recipe id>.jpg`, `<recipe id>-<time>.jpg`, `chat-…`). Builds before this change stopped there:
the file was never uploaded and no pointer was written, so no other phone could ever show it.

After every sync the phone now (`PhotoSync.shareLocal`):

1. Looks at each recipe whose photo is a file of its own (not `server-<sha256>.<ext>`). A recipe is left alone when the
   server's photo for it has not been downloaded yet (the server's wins), when the server already points at this very
   photo, or when the file isn't a JPEG, PNG or WebP of at most 8 MiB (remembered, never retried, never deleted).
   Each file's hash is remembered by path, size and modification time, so nothing is read twice.
2. Asks `POST /api/images/missing` which of the hashes the server lacks, and uploads only those, each once.
3. Commits one `set_recipe_image` change per photo (in groups of 200) **after** its bytes are on the server, and pushes
   them in the same sync. The phone marks the hash as already downloaded, because the local file holds those bytes.

It stops after about two minutes and carries on at the next sync, so a library of thousands uploads over a few syncs. An
unreachable server, or any upload that fails, leaves the rest for the next sync. Nothing is deleted on either side. The
sync screen's Photos line says how many were shared and how many are left. "Check photos now" does the same.

This is also how photos that predate the fix reach the server: the phone that holds them uploads them the first time it
syncs after the update, with nothing for the person to do. Other phones then download them through the usual pointers
(`GET /api/sync/photos` on first sync after an update, or the feed).

For recipes imported from another app's export, the server can also fill the pictures in from the export folder itself:
see `backfill_recipe_photos` in [SERVER.md](SERVER.md#back-filling-imported-recipe-pictures).

## Inventory photos

`data.inventoryImages` maps `item:<inventory id>` or `food:<food id>` to a photo's
SHA-256 (an item's own picture wins over its food's), and `set_inventory_image`
changes in the feed move it. The bytes use the same `/api/images` store and the same
`GET /api/sync/photos` check, which also returns `inventoryImages`. The field is left
out of the snapshot while empty and defaults to empty when absent, so older apps and
older servers keep working: an older app skips the unknown change kind (it reports "from a
newer version") and shows no picture.

## Store categories

Two things sync. `data.itemCategories` maps `item:<inventory id>` or `food:<food id>` to a store category id (a
built-in name such as `ASIAN`, or a household-made `cat-<slug>`; an item's own setting wins over its food's), moved by
`set_item_category` changes (`{"kind":"set_item_category","itemId":"i1","category":"ASIAN"}`, `category: null` clears).
`data.household.storeCategories` is the household's category list in display order (id, name, emoji, hidden), changed by
`upsert_store_category` (add, rename, re-emoji, hide, or reorder with `position`), `delete_store_category` (household-made
ones only) and `set_store_categories` (puts the list back; the inverse of the other two). Empty means the built-in eighteen;
the first change writes them all out with the new one, so two phones doing the same thing arrive at the same list.
A built-in missing from a saved list is appended on read. Everything else is worked out on the spot from the name, the
food and the shelf-life kind by `StoreCategories.of`, on the phone and the server alike.

Both fields are left out of the snapshot while empty and default to empty when absent, so older apps and older
servers keep working: an older app skips the unknown change kinds (it reports "from a newer version") and shows the
category it works out itself, and it treats an override naming a household-made category as no override. On the phone
the override map lives in the `meta` table under `item-category:` and the category list inside the household row.

## Conflicts

A batch conflicts when an event **after `baseSeq`, from another device or
the server**, touched any of the same record keys. Mergeable changes
(`Change.mergeable`: inventory counts, levels, moves, use-by dates, checks,
cooked marks, and logging, advancing or finishing a batch being made) don't count: they edit part of a record and apply on top of
whatever else happened, so two phones that each use a can both count. Keys look like
`recipe:<id>`, `recipe-image:<id>`, `plan:<id>`, `inventory:<id>`, `person:<id>` and `match:<name>`.
Resolution is **last writer wins per record**, by `at`:

| Case | Outcome | `winner` |
| --- | --- | --- |
| Some records in the batch are newer on the server, and its changes stand on their own (all planned meals, all meals taken off, or all recipes, foods and recipe photos) | Those records are left out and the rest applies | `"device"`, with the records in `leftOut` |
| The batch is newer than every conflicting event | It applies | `"device"` |
| The batch is older on some record, and its changes belong together (a moved meal, a cook) or none are left | It's skipped, and the device's local copy is overwritten by the pull that follows | `"server"` |

Both cases are reported, so the app can say "Ande changed Tuesday's dinner;
your edit from 9:00 was replaced".

A device's own earlier pushes never conflict with it.

## Shopping-list check-offs

What's checked off a shopping list is the household's, so two people in the
store see what the other has picked up.

- `set_list_check` (`list`, `items`, `checked`) checks items or unchecks them.
  Each item is a record of its own (`check:<list>:<item>`). Checks never count
  as conflicts: if two people touch the same item, the last to reach the server
  stands.
- A list is its dates, plus the trip if it's a travel party's:
  `2026-10-19..2026-10-25`. Phones showing different dates keep separate
  check-offs. `away:<list>` holds what was put away in the kitchen, so nobody
  is asked to put it away again.
- While a list is on screen, a phone syncs its records every 5 seconds, and at
  once after a check. After a failure it waits longer, up to a minute. A
  browser reloads the list when it sees a check go by.
- Check-offs are in the change feed like any other change, but the history
  screens leave them out.
- The first time a phone syncs after updating, it sends the check-offs it had
  for lists that haven't ended yet.

**Update the server before the phones.** A server from before `set_list_check`
doesn't know the change, so a newer phone's check-offs wait until it's updated.

## Several households on one phone

A phone has one household of its own. It can also join others for their shopping
lists only (Shopping, then + beside the lists). Each has its own database,
server address and device token on the phone, so nothing of one reaches another.
Removing one deletes its copy and its token.

**My list**, a person's own list, is kept on the phone and in the phone's
backups. It isn't sent to any server.

## Why this is enough for now, and what's next

- Whole-record last-writer-wins is right for recipes, plan entries and people,
  which are edited rarely and by one person at a time.
- **Known gaps**, deliberately deferred:
  - **Clock skew.** `at` comes from the device clock. Moving to hybrid logical
    clocks (HLC) only changes how `at` is produced, not the protocol.
  - **Merging counters** is done for inventory (`adjust_inventory` and the
    other mergeable changes). A whole-item edit (`upsert_inventory_item`)
    still conflicts with anything else that touched the item.
  - **Log growth.** The feed is the full history. A device that's been offline
    for a very long time should just take a fresh snapshot. A future
    `GET /api/sync/changes` can answer "snapshot required" once old events are
    compacted.
- Sync needs a **device token** (`token create --admin`). Agent tokens can't
  sync; they use the normal tools and proposals.
