# DEX dictionary stream

This is the per-target stream inside the [version 3 dictionary](FORMAT.md#dex-dictionary-version-3).
The following steps specify the reader in consumption order. The writer chooses the spans and
the translations. The reader never searches for matches.

All row, section and image indices start at zero. Visit tables in order unless specified
otherwise. Output sections start zeroed. Use 32-bit wrapping arithmetic for predictions and
deltas. Check ranges before indexing or copying, including when computing an end from a length.
An ID is in 0 through 65535. A missing prediction consumes no hit flag and falls through to
the next choice. The shared Kotlin reader lives in
[the dex package](library/src/commonMain/kotlin/com/linroid/kiff/dex).

## Arithmetic coding

Start with inclusive unsigned 32-bit bounds `lo = 0` and `hi = 0xffffffff` and a big-endian
32-bit code from the stream. Each bit index has independent recent and long-term counts
`(z,o)`, both initially `(1,1)`, and a recent-model weight `w = 16384`. Use floor division.

1. Each model predicts zero with `32768*z/(z+o)`. Call the predictions `r` and `g`.
   Set `p = (r*w + g*(32768-w))/32768` and `mid = lo + (hi-lo)*p/32768` using wide products.
2. If code is at most mid, return bit zero, set hi to mid and use `q = r*w/p`.
   Otherwise return one, set lo to mid + 1 and use `q = (32768-r)*w/(32768-p)`.
3. Set w to `q + floor((16384-q)/256)` clamped to 1 through 32767. Add 4 to the observed
   recent count and 2 to the observed long-term count. If the **pre-increment** sum was at
   least 16 for the recent model or 1024 for the long-term model, halve both updated counts
   of that model, rounding up.
4. While the high bytes of lo and hi agree, shift lo, hi and code left eight bits. Fill the
   low bytes with zero, 255 and the next stream byte respectively. The writer emits that common
   high byte on each shift and finishes with lo in big-endian order. Require code equal to lo
   and the input exactly exhausted at the end of the last section.

All primitives share the models. For context `c` the base index is `256*c`.

- `F(c)` reads a flag at bit index `1008*256+c`. One is true.
- `B(c)` starts node at 1. Eight times, replace node with twice node plus the bit at
  base + node. Subtract 256.
- `S(c)` has high byte `h=B(c)` and low byte `B(512+(131*c+h)%496)`.
- `U(c)` counts consecutive ones at base + 0, base + 1 and so on, stopping on zero or after
  32 ones. For count n = 0 return 0. Otherwise start with 1 and append n−1 bits, high first,
  from consecutive indices starting at base + 32 + min(n(n−1)/2, 190).
- `D(c)` decodes `U(c)` by reversing zigzag into a signed 32-bit integer.

## Code

Concatenate source code sections logically, rounding each length up to four. Use the
[version 2 code walk](FORMAT.md#code) without changing bytes. Mark the debug word in each header
(width four) and the second unit of each translated instruction (width two). Kinds 0 through 3
are field, method, string and type. Limit source headers in total to 65536 per image on average.

Start the source cursor and target position at zero. Until the code section is full, take a gap
of `U(0)` literal bytes. Each is `B(256+(previous & 127)+128*(position%2))`, resetting previous
to zero at the start of a gap. If bytes remain, require an even target position and take a span.
Add twice `D(c)` to the cursor, with c equal to 1 for gap zero, 2 for gaps 1–11, otherwise 14.
Copy `16+2*U(3)` bytes from there. Leave the cursor at the source end. Each span must fit one
source code section and the remaining target, and cannot end halfway through a marked debug word.
Allow at most 131072 spans. Apply the following corrections immediately after each copy.

### Ordinary bytes

Start each span with history zero, all 256 cached changes zero and the previous block marked
as processed. Take blocks of up to 48 bytes, extending a block by two if its last unit starts
a debug word. With `g=min(8,floor(log2(span length)))`, read `F(860+2*g+previousProcessed)`.
A false flag skips the block and resets history to zero. Otherwise process unmarked bytes in
order, stepping over complete operands and debug words.

For source byte x let b be 0 for zero, 1 for 1–15, otherwise 2. Use p for byte parity within
the span, t for the cached change of x, and `r=4*(history & 3)+min(3,popcount(history & 65532))`.

- If `F(560+16*r+8*p+b+4*[t≠0])` is false, change is zero.
- Otherwise reuse t if nonzero and `F(850+2*b+p)` is true. Else take `B(200+p+4*b+2*[t=0])`.
- Cache a nonzero change. Append its nonzero indicator to history, keeping the last 16 bits.
  Write x plus the change modulo 256.

### Reference translations and corrections

Collect the set of old IDs seen at marked operands in the spans. For each source in order and
each kind k in order, start shift at 0 and previous ID at −1. Visit the set in ascending order.
Add `D(c+k)` to shift. Use c = 4 for adjacent IDs, 8 for distances 2–8, otherwise 44. Record
old ID plus shift as the translated ID and require it in range.

Revisit all marked positions in span order. For kind k take the translation on a true
`F(16+k+4*min(6,floor(span length/64)))` and otherwise `S(240+k)`. For debug words index a
zeroed cache by the old low 16 bits. With a zero slot, add `D(12)` to a running offset initially
zero and use that result. Otherwise add `D(13)` to the slot. Store the result in the slot and
write it. For four-aligned target debug positions at least eight, record the correspondence of
the two header starts eight bytes earlier. Later correspondences win.

## Strings and types

Index each source string pool by its string ID offsets relative to the data base. In increasing
offset order require contiguous strings from byte zero. Skip through the first length byte with
its high bit clear, then through the first NUL, allowing up to three trailing bytes after the
last string. Move the preferred source to the front for this step, preserving the others' order.

For each target ID, take an owner with `U(50)` if the previous owner was zero (initially so),
else `U(55)`. An owner equal to source count means a new string of length `U(51)`. Otherwise
require a source number. Add `D(52)` for owner zero or `D(56)` for others to that owner's next
ID (initially zero). Use the resulting source string, set next to its ID + 1 and record the
source-to-target name translation. For each source in turn, walk its physical string order,
skipping untranslated IDs, and link consecutive translated IDs as successors. Later links win.

In target physical order, start previous ID at −1 and streak at zero. If a successor exists
and `F(160+streak)` holds, use it and increment streak up to 3. Otherwise take previous + 1
plus `D(53)` for a zero streak or `D(57)` otherwise, then reset streak. Require a permutation.
Set each string offset to the data base plus bytes produced. Copy matched strings or read new
ones as `B(54)` bytes. Each length must be at least two and fit. Fill up to three remaining
alignment bytes with `B(54)`. Restore the original source numbering for subsequent steps.

For each string ID in order, read `F(180+b)`. On true append this ID as a u32 to the type table.
Use b = 1 for a first byte of 1, else 2 or 3 for a second byte of ASCII L or [ respectively,
else 0. Require exactly the declared number of type rows.

## Source members

Index source class definitions by their low 16-bit type and member tables by the first row
of each declaring type. Read class data while at least four bytes remain. Each record starts
with four unsigned LEB128 counts for static fields, instance fields, direct methods and virtual
methods. Within each group start ID at zero. Read an unsigned ID increment, flags, and for
methods a code offset, all unsigned LEB128 fitting a nonnegative signed 32-bit integer.
Require valid row indices. Remember flags and code offsets by ID and the four counts by the
last member's declaring type if defined. Later records win.

For inversion of a map, visit sources starting immediately before the preferred source and
stepping backwards cyclically, ending with the preferred one. Within each source visit IDs
in increasing order. Assign each mapped target row its source, ignoring out-of-table results.
Later assignments win. Initialise class origins this way from mapped types having member counts.

## Field and method tables

Process fields (k = 0) then methods (k = 1), with `c=60+12*k`. Invert the corresponding code
map to find source rows. A row consists of a declaring type, a field type or prototype, and a
name. The first two columns are u16 and the name is a zero-extended u16 stored as u32.

1. Read declaring types in target order. Predict the translated source declaring type when
   available and add `D(c+1)`. Otherwise add `D(c)` to the preceding type, initially zero.
   Require nondecreasing IDs. For a known source row, update that type translation and set
   the class origin if still missing or if the source type has member counts.
2. For each still unmapped source second-column ID in those rows, mark the first corresponding
   target row. In source order and then ascending source ID order, start shift at zero per
   source and add `D(250+k)` for each marked ID. Set its translation and marked target cell
   to source ID plus shift. Prototype maps start empty.
3. Visit target rows. Where a source row is missing, use the same member ordinal within the
   origin class if it exists. Retain this correspondence for class data. Read the second column
   unless marked, then the name. Use context b = c+2 for the second column and c+6 for names.
   Try the mapped source value, preferring exact name translations over code translations for
   names. If available and `F(b)` holds, use it. Otherwise for names try `F(b+1)` to reuse the
   previous name in this declaring type, initially zero. Fall back to `S(b+2)`. If a source
   value had no prediction, install its translation.

## Class definitions and class data

Walk the reconstructed code as above and index up to 65536 header starts in order. In each
32-byte definition, all eight columns are u32. Visit rows in order.

- Type is previous type + 1 + `D(84)` starting at −1. Require an ID.
- Use the origin definition's nonnegative signed flags if present and `F(164)`, else `U(85)`.
  Use its translated low-16-bit superclass if available and `F(165)`, else −1 if `F(166)`,
  else `S(86)`. Source file is the previous value plus `D(87)`, starting at zero.
- For zero-based columns j = 3, 5, 6, 7, read `F(88+j)`. False gives zero. A true flag for
  column 6 marks the row for class data. Otherwise add `D(96+j)` to that column's last present
  value, initially zero.

For each marked row read its index as previous + 1 + `D(105)`, starting at −1. Require a
permutation of marked rows. Set column 6 to the class-data offset now reached. Produce canonical
unsigned LEB128 class data as described for the source.

- For each group g = 0 through 3, reuse its origin count if available and `F(140+g)`. Otherwise
  use `U(106+g)`. Each count is at most 65536. Then visit all members in group order.
- Predict the first target member row of this declaring type (zero if absent) or the previous
  group-local ID + 1 for subsequent members. Add `D(110+g)`. Require a valid row and
  nonnegative ID increment. Use corresponding source flags when available and `F(144+g)`,
  else `U(114+g)` fitting a nonnegative signed 32-bit integer.
- For methods, `F(118)` false gives offset zero. Otherwise predict the translated source header
  from the code correspondences. If available and `F(148+g)`, use it. Otherwise use the header
  at previous rank + 1 + `D(119+g)`. Both choices must name a header and update the previous
  rank, initially −1 across the entire table. Emit an absolute DEX offset.
- Fill at most three remaining bytes of the section with `B(122)`.

## Prototypes and parameter lists

Read the list count `U(130)`, bounded by 65536 and the section length divided by four. Invert
the prototype map. Each prototype has three u32 columns. Reuse the corresponding translated
source short name if available and `F(131)`, otherwise read `S(135)`. Add `U(136)` to the
preceding return type, starting at zero and requiring an ID. Read `F(137)` for list presence.

Order rows with lists by source image and source list offset, then target row. Put rows lacking
a source list first in target row order. For a repeated nonzero source list, take the previous
rank plus `D(155)`. Otherwise take previous rank + 1 plus `D(138)` for a missing source list
or `D(156)` for an available one. Start at −1. Require in-range ranks. Associate each rank
with the last available source list assigned to it.

For each list in rank order, reuse its source count if available, nonnegative and `F(139)`,
else read `U(140)`. Write the count as u32. For each zero-based parameter j, use the mapped
type from the same source position if present, in bounds and `F(151)`. Otherwise read
`S(152+min(j,2))`. Write u16 types followed by a zero u16 if needed to align the next list
to four bytes, including final padding when space remains. Require an exact fill. Set prototype
offsets to the absolute DEX offsets of the corresponding lists, or zero for absent lists.

## Annotations

Process annotation sets and then directories. Reset state and three previous values to zero
per section. For each u32 take kind `U(185+state)` in 0 through 2. Add `D(190+kind)` to
that kind's previous value and emit the result. Update the previous value only for nonzero
kinds. Set state to kind. Finish the arithmetic stream as specified above.
