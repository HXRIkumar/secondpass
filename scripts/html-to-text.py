#!/usr/bin/env python3
"""Turn a saved release-notes web page into plain text, one block per line.

Usage: python3 -I scripts/html-to-text.py <page.html> <out.txt>

Only the page's main content is kept (the element with id="content" when there is one), so the
table of contents, which repeats every heading, does not end up in the text. Standard library only.
"""
import html.parser
import re
import sys

BLOCKS = {"p", "div", "br", "li", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6", "pre", "dt", "dd", "table"}
VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}


class Text(html.parser.HTMLParser):
    def __init__(self, has_content):
        super().__init__(convert_charrefs=True)
        self.out = []
        self.skip = 0
        self.depth = 0          # open elements inside the content element
        self.inside = not has_content

    def handle_starttag(self, tag, attrs):
        if not self.inside and dict(attrs).get("id") == "content":
            self.inside = True
            self.depth = 0
        if self.inside and tag not in VOID:
            self.depth += 1
        if tag in ("script", "style"):
            self.skip += 1
        if tag in BLOCKS:
            self.out.append("\n")

    def handle_endtag(self, tag):
        if tag in ("script", "style"):
            self.skip -= 1
        if tag in BLOCKS:
            self.out.append("\n")
        if self.inside and tag not in VOID:
            self.depth -= 1
            if self.depth == 0:
                self.inside = False

    def handle_data(self, data):
        if self.inside and not self.skip:
            self.out.append(data)


def main(src, dst):
    page = open(src, encoding="utf-8").read()
    parser = Text(has_content=re.search(r'id="content"', page) is not None)
    parser.feed(page)
    lines = [re.sub(r"[ \t\r\f\v]+", " ", line).strip() for line in "".join(parser.out).split("\n")]
    text = re.sub(r"\n{3,}", "\n\n", "\n".join(lines)).strip() + "\n"
    with open(dst, "w", encoding="utf-8") as f:
        f.write(text)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: html-to-text.py <page.html> <out.txt>")
    main(sys.argv[1], sys.argv[2])
