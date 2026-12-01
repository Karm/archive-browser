// Configuration
const CHART_LABEL_MAX_LENGTH = 12; // Maximum characters for chart X-axis labels before truncation

// Get job name from URL path
const jobName = window.location.pathname.split('/').filter(p => p)[0] || 'unknown';
document.getElementById('job-info').textContent = `Job: ${jobName}`;
document.title = `${jobName} - Archive Browser`;

let currentBuilds = [];

// Load generation timestamp
async function loadGenerationTime() {
    try {
        const response = await fetch('generation-info.json');
        if (response.ok) {
            const data = await response.json();
            const date = new Date(data.generatedEpochMs);
            const formatted = date.toLocaleString('en-US', {
                year: 'numeric',
                month: 'short',
                day: 'numeric',
                hour: '2-digit',
                minute: '2-digit',
                second: '2-digit',
                timeZoneName: 'short'
            });
            document.getElementById('generation-time').textContent = `Generated: ${formatted}`;
        }
    } catch (err) {
        console.warn('No generation-info.json found');
    }
}

// Load trend data
async function loadTrend() {
    try {
        const response = await fetch('trend.json');
        if (!response.ok) {
            console.warn('No trend.json found');
            return;
        }
        currentBuilds = await response.json();

        // Sort by processed timestamp descending (newest first)
        currentBuilds.sort((a, b) => (b.processedTimestamp || 0) - (a.processedTimestamp || 0));

        renderChart(currentBuilds);
        renderBuilds(currentBuilds);
    } catch (err) {
        console.error('Failed to load trend:', err);
        document.getElementById('builds-list').innerHTML =
            '<p>No builds found. trend.json missing or invalid.</p>';
    }
}

// Render builds list
function renderBuilds(builds) {
    const container = document.getElementById('builds-list');

    if (!builds || builds.length === 0) {
        container.innerHTML = '<p>No builds available.</p>';
        return;
    }

    container.innerHTML = builds.map((build, index) => {
        const previous = builds[index + 1];

        const totalFailures = (build.failed || 0) + (build.errors || 0);
        const prevTotalFailures = previous ? ((previous.failed || 0) + (previous.errors || 0)) : 0;

        // Always output span elements (even if empty) for CSS Grid alignment
        const displayName = build.displayName ? `(${build.displayName})` : '';

        let trendContent = '';
        let trendClass = 'trend';
        if (previous) {
            const diff = totalFailures - prevTotalFailures;
            if (diff > 0) {
                trendContent = `+${diff} failures`;
                trendClass = 'regression';
            } else if (diff < 0) {
                trendContent = `${diff} failures`;
                trendClass = 'improvement';
            }
        }

        // Format timestamp if available
        let timestampStr = '';
        if (build.processedTimestamp) {
            const date = new Date(build.processedTimestamp);
            timestampStr = date.toLocaleString('en-US', {
                year: 'numeric',
                month: 'short',
                day: 'numeric',
                hour: 'numeric',
                minute: '2-digit',
                hour12: true,
                timeZoneName: 'short'
            });
        }

        return `
            <div class="build-row" onclick="loadBuildDetail('${build.build}')">
                <span class="build-number">#${build.build}</span>
                <span class="build-status ${build.status}">${build.status}</span>
                <span class="build-stats">${totalFailures}/${build.total} failed • ${build.duration}${timestampStr ? ' • ' + timestampStr : ''}</span>
                <span class="display-name">${displayName}</span>
                <span class="${trendClass}">${trendContent}</span>
            </div>
        `;
    }).join('');
}

// Load build detail
// buildId is a string (not necessarily numeric)
async function loadBuildDetail(buildId) {
    try {
        const response = await fetch(`builds/${encodeURIComponent(buildId)}/report.json`);
        if (!response.ok) {
            alert('Build report not found');
            return;
        }

        const report = await response.json();
        await renderBuildDetail(report);

        document.getElementById('builds-section').style.display = 'none';
        document.getElementById('trend-section').style.display = 'none';
        document.getElementById('detail-section').style.display = 'block';

        // Update URL with anchor for shareable link
        window.location.hash = `build-${encodeURIComponent(buildId)}`;
    } catch (err) {
        console.error('Failed to load build detail:', err);
        alert('Failed to load build detail');
    }
}

// Render build detail
async function renderBuildDetail(report) {
    const container = document.getElementById('build-detail');

    // Load previous build to detect new failures
    let previousFailedTests = [];
    const currentIndex = currentBuilds.findIndex(b => b.build === report.build);
    if (currentIndex >= 0 && currentIndex < currentBuilds.length - 1) {
        try {
            const prevBuild = currentBuilds[currentIndex + 1];
            const prevResponse = await fetch(`builds/${prevBuild.build}/report.json`);
            if (prevResponse.ok) {
                const prevReport = await prevResponse.json();
                previousFailedTests = (prevReport.failedTests || []).map(t =>
                    `${t.className}.${t.methodName}`
                );
            }
        } catch (e) {
            // Previous build not available, that's fine
        }
    }

    const totalFailures = (report.failed || 0) + (report.errors || 0);
    let html = `
        <h3>Build #${report.build} - ${report.status}</h3>
        <p><strong>Tests:</strong> ${totalFailures}/${report.total} failed • ${report.duration}</p>
    `;

    // Check if log file and archive directory exist
    let links = '';
    try {
        const logRes = await fetch(`builds/${report.build}/log`, { method: 'HEAD' });
        if (logRes.ok) {
            links += `<a href="builds/${report.build}/log" target="_blank">[LOG]</a>`;
        }
    } catch (e) {
        // Log doesn't exist, that's fine
    }

    // Check if archive directory exists
    try {
        const archiveRes = await fetch(`builds/${report.build}/archive/`, { method: 'HEAD' });
        if (archiveRes.ok) {
            if (links) links += ' • ';
            links += `<a href="builds/${report.build}/archive/" target="_blank">[ARCHIVE]</a>`;
        }
    } catch (e) {
        // Archive doesn't exist, that's fine
    }

    if (links) {
        html += `<div> • ${links}</div>`;
    }

    if (report.failedTests && report.failedTests.length > 0) {
        html += `<h4>Failed Tests</h4>`;
        html += report.failedTests.map(test => {
            const testKey = `${test.className}.${test.methodName}`;
            const isNew = !previousFailedTests.includes(testKey);
            const newBadge = isNew ? '<span style="color:#ef4444;font-weight:bold;margin-left:8px;">● NEW</span>' : '';
            const xmlLink = test.xmlPath ? ` <a href="builds/${report.build}/${test.xmlPath}" target="_blank">[XML]</a>` : '';

            return `
            <details class="test-failure">
                <summary>
                    <strong>${test.className}</strong>.${test.methodName}${newBadge}${xmlLink}
                </summary>
                <div class="log-content">
                    <p><em>${escapeHtml(test.message)}</em></p>
                    <pre><code>${escapeHtml(test.stackTrace)}</code></pre>
                    ${test.systemOut ? `<h5>System Out:</h5><pre><code>${escapeHtml(test.systemOut)}</code></pre>` : ''}
                    ${test.systemErr ? `<h5>System Err:</h5><pre><code>${escapeHtml(test.systemErr)}</code></pre>` : ''}
                </div>
            </details>
        `;
        }).join('');
    } else {
        html += `<p>No failures.</p>`;
    }

    container.innerHTML = html;
}

// Back button
document.getElementById('back-btn').addEventListener('click', () => {
    document.getElementById('detail-section').style.display = 'none';
    document.getElementById('builds-section').style.display = 'block';
    document.getElementById('trend-section').style.display = 'block';
    window.location.hash = '';
});

// Render trend chart with horizontal scrolling and clickable labels
function renderChart(builds) {
    const container = document.getElementById('trend-chart');
    if (!builds || builds.length === 0) {
        container.innerHTML = '<p>No data to chart</p>';
        return;
    }

    // Reverse to show oldest first (left to right)
    const chartBuilds = [...builds].reverse();

    // Calculate dynamic width: minimum 50px per build for readability
    const MIN_PX_PER_BUILD = 50;
    const containerWidth = container.clientWidth || 1000;
    const calculatedWidth = Math.max(containerWidth, chartBuilds.length * MIN_PX_PER_BUILD);

    // Clear container and create scrollable wrapper
    container.innerHTML = '';
    container.style.position = 'relative';

    // Create legend at top (above chart)
    const legendDiv = document.createElement('div');
    legendDiv.style.cssText = 'margin-bottom: 15px; display: flex; gap: 25px; font-size: 14px; padding-left: 60px;';
    const legends = [
        { label: 'Total', color: '#3b82f6' },
        { label: 'Failed', color: '#ef4444' },
        { label: 'Errors', color: '#f97316' },
        { label: 'Skipped', color: '#eab308' }
    ];
    legends.forEach(leg => {
        const item = document.createElement('span');
        item.style.cssText = 'display: inline-flex; align-items: center; gap: 8px;';
        item.innerHTML = `<span style="display:inline-block;width:20px;height:3px;background:${leg.color}"></span>${leg.label}`;
        legendDiv.appendChild(item);
    });
    container.appendChild(legendDiv);

    // Create chart area wrapper with fixed Y-axis and scrollable content
    const chartAreaWrapper = document.createElement('div');
    chartAreaWrapper.style.cssText = 'display: flex; position: relative;';

    // Fixed Y-axis canvas (left side, does not scroll)
    const yAxisCanvas = document.createElement('canvas');
    yAxisCanvas.width = 60;  // Width for Y-axis labels
    yAxisCanvas.height = 350;
    yAxisCanvas.style.cssText = 'display: block; flex-shrink: 0;';

    // Create horizontal scroll wrapper for main chart
    const scrollWrapper = document.createElement('div');
    scrollWrapper.style.cssText = 'overflow-x: auto; overflow-y: hidden; position: relative; cursor: grab; flex: 1;';
    scrollWrapper.className = 'chart-scroll-wrapper';

    // Create canvas with dynamic width (without left padding since Y-axis is separate)
    const canvas = document.createElement('canvas');
    canvas.width = calculatedWidth - 60;  // Subtract Y-axis width
    canvas.height = 350;
    canvas.style.display = 'block';
    canvas.style.width = (calculatedWidth - 60) + 'px';

    // Canvas wrapper for positioning overlay
    const canvasWrapper = document.createElement('div');
    canvasWrapper.style.cssText = 'position: relative; display: inline-block;';
    canvasWrapper.appendChild(canvas);
    scrollWrapper.appendChild(canvasWrapper);

    chartAreaWrapper.appendChild(yAxisCanvas);
    chartAreaWrapper.appendChild(scrollWrapper);
    container.appendChild(chartAreaWrapper);

    // Auto-scroll to show latest (rightmost) builds
    setTimeout(() => {
        scrollWrapper.scrollLeft = scrollWrapper.scrollWidth - scrollWrapper.clientWidth;
    }, 0);

    // Main chart context (scrollable)
    const ctx = canvas.getContext('2d');
    const paddingRight = 40;
    const paddingTop = 40;
    const paddingBottom = 80; // Space for rotated X-axis labels (legend moved to top)
    const chartHeight = canvas.height - paddingTop - paddingBottom;
    const width = canvas.width - paddingRight;

    // Y-axis context (fixed, does not scroll)
    const yAxisCtx = yAxisCanvas.getContext('2d');
    const yAxisPaddingLeft = 5;
    const yAxisPaddingRight = 5;

    // Find max value for Y axis with smart scaling
    const maxTotal = Math.max(...chartBuilds.map(b => b.total || 0));

    // Calculate yMax: round up to next nice number based on magnitude
    let yMax;
    if (maxTotal === 0) {
        yMax = 10;  // Default minimum scale
    } else {
        // Find order of magnitude
        const magnitude = Math.pow(10, Math.floor(Math.log10(maxTotal)));
        // Nice intervals: 1, 2, 5, 10, 20, 50, 100, 200, 500, etc.
        const niceNumbers = [1, 2, 5, 10];

        // Find smallest nice number >= maxTotal
        for (let nice of niceNumbers) {
            const candidate = nice * magnitude;
            if (candidate >= maxTotal) {
                yMax = candidate;
                break;
            }
        }

        // If no match (maxTotal > 10*magnitude), use next magnitude
        if (!yMax) {
            yMax = 10 * magnitude;
        }

        // Add 10% headroom for visual clarity
        if (yMax === maxTotal) {
            yMax = Math.ceil(maxTotal * 1.1);
        }
    }

    // Calculate Y-axis step size
    let step;
    if (yMax <= 10) {
        step = (yMax <= 4) ? 1 : 2;
    } else if (yMax <= 20) {
        step = 5;
    } else {
        const idealStep = yMax / 5;
        const magnitude = Math.pow(10, Math.floor(Math.log10(idealStep)));
        const normalized = idealStep / magnitude;
        if (normalized <= 1.5) {
            step = magnitude;
        } else if (normalized <= 3.5) {
            step = 2 * magnitude;
        } else {
            step = 5 * magnitude;
        }
    }
    const numTicks = Math.floor(yMax / step) + 1;

    // Draw Y-axis on fixed canvas (does not scroll)
    yAxisCtx.fillStyle = '#666';
    yAxisCtx.font = '12px sans-serif';
    yAxisCtx.textAlign = 'right';
    yAxisCtx.strokeStyle = '#333';
    yAxisCtx.lineWidth = 1;

    // Y-axis vertical line
    yAxisCtx.beginPath();
    yAxisCtx.moveTo(yAxisCanvas.width - yAxisPaddingRight, paddingTop);
    yAxisCtx.lineTo(yAxisCanvas.width - yAxisPaddingRight, paddingTop + chartHeight);
    yAxisCtx.stroke();

    // Y-axis labels
    for (let i = 0; i < numTicks; i++) {
        const value = i * step;
        const y = paddingTop + chartHeight - (chartHeight * value / yMax);
        yAxisCtx.fillText(value, yAxisCanvas.width - yAxisPaddingRight - 5, y + 4);
    }

    // Draw main chart axes and grid on scrollable canvas
    ctx.strokeStyle = '#333';
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(0, paddingTop);
    ctx.lineTo(0, paddingTop + chartHeight);
    ctx.lineTo(width, paddingTop + chartHeight);
    ctx.stroke();

    // Grid lines on main chart
    ctx.strokeStyle = '#eee';
    for (let i = 0; i < numTicks; i++) {
        const value = i * step;
        const y = paddingTop + chartHeight - (chartHeight * value / yMax);
        ctx.beginPath();
        ctx.moveTo(0, y);
        ctx.lineTo(width, y);
        ctx.stroke();
    }

    // X axis labels (build numbers) - rotated with more space between them
    ctx.textAlign = 'right';
    ctx.font = '11px sans-serif';
    ctx.fillStyle = '#666';
    const xStep = width / (chartBuilds.length - 1 || 1);

    // Create clickable overlay for X-axis labels
    const labelOverlay = document.createElement('div');
    labelOverlay.style.cssText = `position: absolute; bottom: 0; left: 0; width: ${width}px; height: 80px; pointer-events: auto;`;

    chartBuilds.forEach((build, i) => {
        const x = i * xStep;

        // Truncate long build IDs but show full ID on hover
        let buildLabel = `#${build.build}`;
        if (buildLabel.length > CHART_LABEL_MAX_LENGTH + 2) {
            buildLabel = buildLabel.substring(0, CHART_LABEL_MAX_LENGTH) + '..';
        }

        // Draw rotated text on canvas
        ctx.save();
        ctx.translate(x, paddingTop + chartHeight + 20);
        ctx.rotate(-Math.PI / 4); // -45 degrees
        ctx.fillText(buildLabel, 0, 0);
        ctx.restore();

        // Create clickable area for this label
        const clickArea = document.createElement('a');
        clickArea.href = `#build-${build.build}-${build.processedTimestamp}`;
        clickArea.title = `Build #${build.build} - Click to view details`;
        clickArea.style.cssText = `position: absolute; left: ${i * xStep - 20}px; bottom: 0; width: 40px; height: 80px; cursor: pointer; z-index: 10;`;
        clickArea.onclick = (e) => {
            e.preventDefault();
            loadBuildDetail(build.build);
        };
        labelOverlay.appendChild(clickArea);
    });

    canvasWrapper.appendChild(labelOverlay);

    // Helper function to plot line
    function plotLine(data, color, label) {
        ctx.strokeStyle = color;
        ctx.lineWidth = 2;
        ctx.beginPath();

        chartBuilds.forEach((build, i) => {
            const x = i * xStep;
            const value = data(build) || 0;
            const y = paddingTop + chartHeight - (chartHeight * value / yMax);

            if (i === 0) {
                ctx.moveTo(x, y);
            } else {
                ctx.lineTo(x, y);
            }
        });

        ctx.stroke();
    }

    // Plot lines
    plotLine(b => b.total, '#3b82f6', 'Total');      // Blue
    plotLine(b => b.failed, '#ef4444', 'Failed');    // Red
    plotLine(b => b.errors || 0, '#f97316', 'Errors'); // Orange
    plotLine(b => b.skipped || 0, '#eab308', 'Skipped'); // Yellow

    // Legend is now rendered at top (see legendDiv above)
}

// Escape HTML to prevent XSS
function escapeHtml(text) {
    const div = document.createElement('div');
    div.textContent = text;
    return div.innerHTML;
}

// Initialize
loadTrend();
loadGenerationTime();

// Check URL hash on page load for shareable links
window.addEventListener('DOMContentLoaded', () => {
    const hash = window.location.hash;
    if (hash && hash.startsWith('#build-')) {
        const buildId = decodeURIComponent(hash.substring(7));
        if (buildId) {
            // Wait for trend to load first
            setTimeout(() => loadBuildDetail(buildId), 500);
        }
    }
});
