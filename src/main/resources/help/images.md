# /images [on|off]

`/images` loads the pictures in the last markdown document.

A markdown file can name pictures on the web. They are never loaded by the page itself: each shows as `[image] description`, with a **Load from example.org** button that names the host. A click loads that one picture. `/images` loads every picture in the last document and tells you which hosts it is asking, up to 20 pictures. `/images on` does the same for every document you show, until you type `/images off` or reload the page.

Pictures are fetched by the Shellogue server, not by your browser, and only over https from a real host name. It refuses addresses on private networks, anything that is not really a PNG, JPEG, GIF or WebP, and very large files. If your administrator has not turned this on, `/images` says so and the pictures stay as names with a link.

Pictures written into the file itself (a `data:` address) are always shown.
