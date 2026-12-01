// Landing page: fetch the job directory listing and render a sortable table.
// External file (not inline) so the CSP can be script-src 'self' with no
// 'unsafe-inline'. No inline onclick handlers either, for the same reason.
(function () {
    var sortState = 0;   // 0=name asc, 1=name desc, 2=mtime asc, 3=mtime desc
    var dirs = null;
    var content = document.getElementById('content');

    function render() {
        // Build rows as one HTML string (fastest for large datasets - single allocation).
        // Before you touch this part, test on 25000+ job dirs, please.
        var rows = '';
        for (var i = 0; i < dirs.length; i++) {
            var d = dirs[i];
            rows += '<tr><td><a href="' + d.name + '/" class="dir">' + d.name + '</a></td><td>' + new Date(d.mtime).toLocaleString() + '</td></tr>';
        }

        var nameArrow = sortState === 0 ? ' ▲' : (sortState === 1 ? ' ▼' : '');
        var mtimeArrow = sortState === 2 ? ' ▲' : (sortState === 3 ? ' ▼' : '');

        content.innerHTML =
            '<table><thead><tr>' +
            '<th data-sort="0">Name' + nameArrow + '</th>' +
            '<th data-sort="1">Last Modified' + mtimeArrow + '<span class="count">(' + dirs.length + ' jobs)</span></th>' +
            '</tr></thead><tbody>' + rows + '</tbody></table>';
    }

    // Sort in-place (reduce allocations).
    function sort(col) {
        if (col === 0) {
            if (sortState === 0) { sortState = 1; dirs.reverse(); }
            else { sortState = 0; dirs.sort(function (a, b) { return a.name < b.name ? -1 : (a.name > b.name ? 1 : 0); }); }
        } else {
            if (sortState === 2) { sortState = 3; dirs.reverse(); }
            else { sortState = 2; dirs.sort(function (a, b) { return new Date(a.mtime).getTime() - new Date(b.mtime).getTime(); }); }
        }
        render();
    }

    // One delegated listener on the stable container (innerHTML is replaced each render).
    content.addEventListener('click', function (e) {
        var th = e.target.closest ? e.target.closest('th[data-sort]') : null;
        if (th) sort(parseInt(th.getAttribute('data-sort'), 10));
    });

    fetch('/api/root-listing/')
        .then(function (r) { return r.json(); })
        .then(function (data) {
            dirs = [];
            for (var i = 0; i < data.length; i++) {
                if (data[i].type === 'directory' && data[i].name !== '..') dirs.push(data[i]);
            }
            dirs.sort(function (a, b) { return a.name < b.name ? -1 : (a.name > b.name ? 1 : 0); });
            render();
        })
        .catch(function (err) {
            content.innerHTML = '<p style="color:red">Error loading directory: ' + err.message + '</p>';
        });
})();
