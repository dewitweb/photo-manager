// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

// The link is only created after the user accepts the warning, and on every visit again: nothing is remembered.
(function () {
  "use strict";
  // Only the official "latest release" page of the project; never a direct file link.
  var RELEASES = "https://github.com/dewitweb/photo-manager/releases/latest";
  var choice = document.getElementById("choice");
  var download = document.getElementById("download");
  var declined = document.getElementById("declined");
  var link = document.getElementById("link");

  choice.hidden = false;

  document.getElementById("accept").addEventListener("click", function () {
    link.textContent = "";
    var a = document.createElement("a");
    a.href = RELEASES;
    a.rel = "noopener noreferrer";
    a.textContent = RELEASES;
    link.appendChild(a);
    declined.hidden = true;
    download.hidden = false;
  });

  document.getElementById("decline").addEventListener("click", function () {
    link.textContent = "";
    download.hidden = true;
    declined.hidden = false;
  });
})();
