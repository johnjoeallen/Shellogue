// Ctrl+Up / Ctrl+Down between output panels: where the view has to scroll to. Only geometry, so it can be tried on its own.
//
// Ctrl+Up brings the top of the nearest panel that starts above the screen to the top of the view: a large panel whose top is
// not visible, else the one before it. Ctrl+Down brings the bottom of the first panel that runs below the screen to the bottom
// of the view, and when that panel is wholly below the screen, its top to the top of the view. Nowhere to go: null.

const HOP_EDGE = 4;    // px: closer than this counts as already aligned
const HOP_MARGIN = 8;  // px of space left beside the edge that is brought into view

/** {el, by}: the panel and how far to scroll the view (negative is up), or null. {@code panels} are in page order. */
export function hopTarget(direction, view, panels) {
  const vr = view.getBoundingClientRect();
  const rects = panels.map((el) => ({ el, r: el.getBoundingClientRect() }));
  if (direction < 0) {
    const q = [...rects].reverse().find(({ r }) => r.top < vr.top - HOP_EDGE);
    return q ? { el: q.el, by: q.r.top - vr.top - HOP_MARGIN } : null;
  }
  const p = rects.find(({ r }) => r.bottom > vr.bottom + HOP_EDGE);
  if (!p) return null;
  if (p.r.top > vr.bottom - HOP_EDGE) return { el: p.el, by: p.r.top - vr.top - HOP_MARGIN };
  return { el: p.el, by: p.r.bottom - vr.bottom + HOP_MARGIN };
}
