# Changelog

What a consumer sees change, newest first. `0.3.0` and earlier are described on the
[releases page](https://github.com/uny/a2ui-compose/releases).

## 0.4.0

Follows A2UI v1.0 as upstream publishes it today, up to google/A2UI `c2e13e5a6` (2026-12-23).
**This is a breaking release**: v1.0 changed its wire format on the way to current, so `0.3.0` cannot
read what current agents send, and `0.4.0` cannot read what `0.3.0` was sent. Move the agent and the
app together. [Migrating from 0.3.0](#migrating-from-030) says what to change.

No floor moves: Kotlin, Compose Multiplatform, `compileSdk` and `minSdk` are those of `0.3.0`.

### Breaking

- **Wire format.** The envelope `version` is `"1.0"`, a binding is `{"@path": …}` and a function call is
  `{"@call": …}`. The earlier spellings are not read (#129).
- **Component envelope keys** are written as `@catalogId`, `@accessibility`, `@metadata` and `@checks`.
  The bare names are still read (#146).
- **Data model writes** follow the JSON Pointer rules the upstream SDKs share: a `null` leaves a hole in
  an array instead of removing the element, `-` no longer appends, and a write does not pass through a
  string, number or boolean (#129).
- **`__proto__`, `constructor` and `prototype` are refused as path segments**, on read and on write. A
  binding to `/car/constructor` reads as absent (#129).
- **Checks fail where they used to be skipped.** A condition that holds an explicit `null`, is a
  function returning `null`, or is not a boolean now fails unless it reads as true, so a `Button` it
  gates is disabled. A path whose data has not arrived is still skipped (#133, #138, #140).
- **Binary compatibility.** Four classes in `a2ui-core` gain a trailing constructor parameter with a
  default: `ActionMessage`, `CallRendererFunctionMessage`, `CatalogDefinition` and
  `RendererEffect.RendererFunctionRequested`. Code compiled against `0.3.0` must be recompiled. The
  public API of the other three modules is unchanged.

### Added

- `ActionMessage.catalogId`, set when the component an action came from is not from the surface's
  default catalog (#146).
- `surfaceId` on `CallRendererFunctionMessage` and `RendererEffect.RendererFunctionRequested`, and
  `CatalogDefinition.metadata`. `0.3.0` refused a message or a catalog that carried them (#129).
- `JsonPointer.parseBinding` and `JsonPointer.MAX_ARRAY_INDEX`; `KEY` on `DataBinding`, `FunctionCall`
  and `Checkable`, and `Checkable.LEGACY_KEY`; `unescapeReservedKeys` (#129, #146).

### Changed

- Inside a list template, a binding whose path is empty or `.` is the item being drawn (#146).
- `length` counts the elements of an array, and `pluralize` matches `zero`, `one` and `two` to 0, 1 and 2
  before it asks the locale (#146).
- Deleting a surface that does not exist does nothing, where it raised (#146).
- `CatalogValidator` refuses a component `id` that is not a UAX #31 identifier (`user-card`). Decoding and
  drawing still accept it (#146).

### Fixed

- A `Modal` opens when its trigger `Button` is activated by keyboard or by a screen reader, which used
  to dispatch the button's action and leave the dialog shut. A trigger disabled by a failing check no
  longer opens it on a tap. In a larger trigger that holds a `Button`, only the button opens the
  dialog (#144).
- A catalog may declare the four `@` envelope keys as properties of a component, where the whole catalog
  was refused. Thanks to @SebDam2k, whose first contribution this is (#137).
- A check whose result carries a `null` message or a severity the protocol does not define is reported
  as a failure instead of being dropped (#133).

### Deprecated

- `JsonPointer.APPEND`. Writing at `-` on an array is now refused; write at the array's size to append (#129).

### Migrating from 0.3.0

**1. Check what your agent sends.** It must send `"version": "1.0"`. Python `a2ui-agent-sdk` 0.12.0 and
npm `@a2ui/agent` 0.3.0, and later releases of both, also write the `@` envelope keys. Messages you write
by hand, store, or keep in test fixtures change like this:

| | `0.3.0` | `0.4.0` |
|:--|:--|:--|
| Envelope, and the key of the renderer's capabilities | `"version": "v1.0"` | `"version": "1.0"` |
| Binding | `{"path": "/email"}` | `{"@path": "/email"}` |
| Function call | `{"call": "email", "args": …}` | `{"@call": "email", "args": …}` |
| Checks, and the other three envelope keys | `"checks": […]` | `"@checks": […]` (`"checks"` is still read) |
| List template | `{"componentId": "row", "path": "/rows"}` | the same: this `path` takes no `@` |
| A literal object in a component, with a key that starts with one `@` | `{"@type": …}` | `{"@@type": …}` |

**Change all of them, not only the version.** A message with the old version is refused with an
`A2uiFormatException`. One with the new version and the old `{"path": …}` raises nothing and draws a
broken surface: a bound `Text` is empty, and an action's `context` carries the object `{"path": …}` to the
agent instead of the value. A `context` with an unescaped `{"@type": …}` is not sent at all.

**2. Look for array writes**, in the agent's `updateDataModel` and in your own `A2uiRenderer.write`:

| Write | `0.3.0` | `0.4.0` |
|:--|:--|:--|
| `null` at `/xs/1` of `[1, 2, 3]` | `[1, 3]` | `[1, null, 3]`; a list draws an empty row for it |
| A value at `/xs/-` | appends | refused |
| A value at `/xs/5` of `[1, 2]` | refused | pads with `null`, up to index 10000 |
| A value at `/items/0` of `{}` | `{"items": {"0": …}}` | `{"items": […]}` |
| A value at `/a/b` where `/a` is a string | replaces the string | refused |

A refused `updateDataModel` raises `A2uiStateException` from `A2uiRenderer.apply`. A refused
`A2uiRenderer.write` raises nothing and leaves the data as it was, so look for `JsonPointer.APPEND` and
`"/-"` in your code: those writes now do nothing.

To remove a row, write the whole array without it. To append, write at the index equal to its size.

**3. Recompile, and change these if you use them:**

- A renderer of your own that reads `property("checks")`: call `checkFailures()`, or read
  `Checkable.KEY` and fall back to `Checkable.LEGACY_KEY`.
- A custom catalog whose function schemas name the `call` property: rename it to `@call`. The old one still
  decodes, but `CatalogValidator` then refuses every call to its functions.
- Data with a key named `constructor`, `prototype` or `__proto__` that a binding reads: rename the key.
- `JsonPointer.parse` on the path of a binding in a list template: use `JsonPointer.parseBinding`.
- `A2ui.PROTOCOL_VERSION` is a `const`, so a module that is not recompiled keeps the value `"v1.0"`.

**4. Try the forms that gate a `Button` with checks.** A condition that holds an
explicit `null`, or a value that is not a boolean, used to be skipped. Now `null`, `0`, an array, an
object without a boolean `valid`, and any string but `"true"` disable the button; `"true"`, in any letter
case, and other numbers leave it enabled.

### Known limitations

- Tested against the messages upstream's Agent SDK builders must write and upstream's examples, not
  against a running agent.
- The Compose UI tests do not run on Android or Kotlin/JS, and nothing has been drawn on an Android
  device for this release. The renderers are covered on JVM, macOS, iOS and wasmJs, and Kotlin/JS by the
  Gallery.
- `boolean()` reads a number, or a string other than `true` and `false`, as absent, while a check reads
  it by the protocol's table (#136). A change there would be breaking.
- A `Modal` trigger built on another interactive control, such as a `CheckBox`, opens on a tap and not
  from the keyboard or a screen reader (#144).
- The keys of a catalog's `metadata` are not checked, and upstream's URL policy, still a draft, is not
  applied (#146).
