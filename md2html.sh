#!/bin/bash
#
# md2html.sh - Convert markdown to branded HTML
#
# Usage: md2html.sh <input.md> [contact_email]
#
# Converts a markdown file to HTML with Archive Browser branding.
# The <title> tag uses the input filename (without extension).
# The <h1 class="title"> remains "Archive Browser".
#

set -e

if [ $# -lt 1 ]; then
    echo "Usage: $0 <input.md> [contact_email]" >&2
    echo "" >&2
    echo "Example:" >&2
    echo "  $0 docs/EXAMPLES.md karm@ibm.com" >&2
    exit 1
fi

INPUT="$1"
CONTACT_EMAIL="${2:-karm@ibm.com}"

if [ ! -f "$INPUT" ]; then
    echo "ERROR: Input file not found: $INPUT" >&2
    exit 1
fi

if [[ ! "$INPUT" =~ \.md$ ]]; then
    echo "ERROR: Input file must have .md extension: $INPUT" >&2
    exit 1
fi

# Derive output filename (same directory, .md -> .html)
OUTPUT="${INPUT%.md}.html"

# Extract filename without path or extension for <title> tag
BASENAME=$(basename "$INPUT" .md)

echo "Converting $INPUT -> $OUTPUT"
echo "Title: $BASENAME"
echo "Contact: $CONTACT_EMAIL"

pandoc "$INPUT" -f gfm -t html --metadata title="$BASENAME" \
  --template <(echo '<!DOCTYPE html>
<html>
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>$title$</title>
$for(header-includes)$
  $header-includes$
$endfor$
</head>
<body>
  <header id="title-block-header"><h1 class="title">Archive Browser</h1></header>
$body$
$for(include-after)$
  $include-after$
$endfor$
</body>
</html>') \
  -H <(echo '<style>
    body { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; line-height: 1.6; color: #333; background: #f5f5f5; max-width: 1000px; margin: 0 auto; padding: 2rem 5%; box-sizing: border-box; }
    header#title-block-header h1.title { margin-top: 0; color: #2c3e50; border-bottom: 2px solid #2c3e50; padding-bottom: 0.5rem; }
    h1, h2, h3, h4, h5 { color: #2c3e50; margin-top: 2rem; }
    a { color: #3498db; text-decoration: none; }
    a:hover { text-decoration: underline; }
    hr { margin: 2rem 0; border: none; border-top: 1px solid #ddd; }
    pre { font-family: Monaco, Menlo, monospace; font-size: 14px; background: #fff; padding: 1rem; border: 1px solid #ddd; overflow-x: auto; white-space: pre; border-radius: 4px; margin: 1.5rem 0; }
    code { font-family: Monaco, Menlo, monospace; font-size: 14px; background: #e8e8e8; padding: 0.2rem 0.4rem; border-radius: 3px; }
    pre code { background: transparent; padding: 0; }
    table { width: 100%; border-collapse: collapse; margin: 1.5rem 0; background: #fff; border: 1px solid #ddd; }
    th, td { padding: 0.75rem 1rem; text-align: left; border-bottom: 1px solid #ddd; }
    th { background: #f8f9fa; font-weight: 600; border-bottom: 2px solid #ddd; }
  </style>') \
  -A <(echo "<footer style=\"margin-top: 4rem; padding-top: 1.5rem; border-top: 1px solid #ddd; text-align: center; font-size: 0.9rem; color: #666;\">
    Need to talk to a human? Contact <a href=\"mailto:$CONTACT_EMAIL\">$CONTACT_EMAIL</a>
  </footer>") \
  -o "$OUTPUT"

echo "Generated: $OUTPUT"
