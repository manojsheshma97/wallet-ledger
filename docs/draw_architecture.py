"""Draws the architecture diagram, wide for computers and tall for phones.

The files work on their own, so the README, the app and a website can all use them.
Run: python3 docs/draw_architecture.py      (writes src/main/resources/static/architecture*.svg)
"""
from pathlib import Path

OUT = Path(__file__).resolve().parent.parent / "src/main/resources/static"
STYLE = """<style>
.bg{fill:#fff}.box{fill:#f5f5f7}.key{fill:#0071e3}.t{fill:#1d1d1f;font-weight:600;font-size:15px}
.s{fill:#6e6e73;font-size:12.5px}.h{fill:#6e6e73;font-weight:600;font-size:13px}.key~.t,.key~.s{fill:#fff}
.a{stroke:#8e8e93;stroke-width:1.5;fill:none}
@media(prefers-color-scheme:dark){.bg{fill:#1c1c1e}.box{fill:#2c2c2e}.t{fill:#f5f5f7}.s,.h{fill:#a1a1a6}}
text{font-family:system-ui,-apple-system,"Helvetica Neue",Arial,sans-serif}</style>"""
# (heading, [(title, line 1, line 2, is the main box)])
MOVE = ("Move money: one database transaction", [
    ("Web page or caller", "Sends a key with each", "request, so repeats are safe", False),
    ("API", "Spring Boot checks", "the request", False),
    ("Ledger service", "Locks both wallets in id", "order, checks limits", True),
    ("PostgreSQL", "Balances, history and", "waiting events, together", True)])
BANK = ("Collect a deposit: in the background", [
    ("Payment worker", "Claims one payment, with a", "lease in case it crashes", False),
    ("Circuit breaker", "Stops calling a bank", "that keeps failing", False),
    ("Bank", "Charges a payment id once,", "so a retry is safe", False),
    ("Ledger service", "Credits the wallet once", "the bank says yes", True)])
EVENTS = ("Tell other services", [
    ("Outbox", "Events saved with the money,", "never one without the other", True),
    ("Publisher", "One sender at a time keeps", "each wallet's order", False),
    ("Kafka", "One transaction for", "each batch", False),
    ("Other services", "Read every balance change,", "at least once", False)])
ROWS = (MOVE, BANK, EVENTS)
W, H = 200, 92
LABEL = ("Architecture. A request goes through the API to the ledger service, which changes balances, history and events in one "
         "PostgreSQL transaction. A worker collects deposits from the bank through a circuit breaker. A publisher sends saved events to Kafka.")


def box(x, y, item, width=W):
    title, one, two, key = item
    return (f'<g><rect class="{"key" if key else "box"}" x="{x}" y="{y}" width="{width}" height="{H}" rx="16"/>'
            f'<text class="t" x="{x + 16}" y="{y + 29}">{title}</text><text class="s" x="{x + 16}" y="{y + 51}">{one}</text>'
            f'<text class="s" x="{x + 16}" y="{y + 69}">{two}</text></g>')


def arrow(x1, y1, x2, y2):
    """A straight line with a small head, going right or down."""
    head = f"M{x2 - 7} {y2 - 5}L{x2} {y2}L{x2 - 7} {y2 + 5}" if y1 == y2 else f"M{x2 - 5} {y2 - 7}L{x2} {y2}L{x2 + 5} {y2 - 7}"
    return f'<path class="a" d="M{x1} {y1}L{x2} {y2}"/><path class="a" d="{head}"/>'


def picture(width, height, parts):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {width} {height}" role="img" aria-label="{LABEL}">{STYLE}'
            f'<rect class="bg" width="{width}" height="{height}" rx="18"/>{"".join(parts)}</svg>\n')


def wide():
    gap, left, parts = 28, 24, []
    x = [left + i * (W + gap) for i in range(4)]
    for row, (heading, items) in enumerate(ROWS):
        y = 52 + row * 150
        parts.append(f'<text class="h" x="{left}" y="{y - 18}">{heading}</text>')
        parts += [box(x[i], y, item) for i, item in enumerate(items)]
        parts += [arrow(x[i] + W + 5, y + H / 2, x[i + 1] - 5, y + H / 2) for i in range(3)]
    return picture(x[3] + W + left, 52 + 2 * 150 + H + 24, parts)


def tall():
    width, left, step, parts, y = 300, 20, H + 26, [], 46
    for heading, items in ROWS:
        parts.append(f'<text class="h" x="{left}" y="{y - 16}">{heading}</text>')
        for i, item in enumerate(items):
            parts.append(box(left, y, item, width - 2 * left))
            if i < 3:
                parts.append(arrow(width / 2, y + H + 4, width / 2, y + step - 4))
            y += step
        y += 26
    return picture(width, y - 32, parts)


(OUT / "architecture.svg").write_text(wide())
(OUT / "architecture-phone.svg").write_text(tall())
