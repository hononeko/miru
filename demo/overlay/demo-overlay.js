(function () {
	'use strict';

	var BANNER_ID = 'miru-demo-banner';
	var UPLOAD_TOOLTIP = 'File uploads are disabled in read-only demo mode.';

	function createBanner() {
		var banner = document.createElement('div');
		banner.id = BANNER_ID;
		banner.className = 'miru-demo-banner';
		banner.setAttribute('role', 'region');
		banner.setAttribute('aria-label', 'Demo mode notice');
		banner.setAttribute('data-testid', 'demo-mode-banner');

		var inner = document.createElement('div');
		inner.className = 'miru-demo-banner__inner';

		var left = document.createElement('div');
		left.className = 'miru-demo-banner__left';

		var tag = document.createElement('span');
		tag.className = 'miru-demo-banner__tag';
		tag.textContent = 'Demo';

		var text = document.createElement('p');
		text.className = 'miru-demo-banner__text';

		var shortCopy = document.createElement('span');
		shortCopy.className = 'miru-demo-banner__text-short';
		shortCopy.textContent = 'Simulated media servers · Read-only preview.';

		var fullCopy = document.createElement('span');
		fullCopy.className = 'miru-demo-banner__text-full';
		fullCopy.textContent =
			'Live preview with simulated media servers — read-only mode (appearance & display preferences save in this browser).';

		text.appendChild(shortCopy);
		text.appendChild(fullCopy);
		left.appendChild(tag);
		left.appendChild(text);

		var link = document.createElement('a');
		link.className = 'miru-demo-banner__link';
		link.href = 'https://hononeko.app/miru/guide/';
		link.target = '_blank';
		link.rel = 'noopener noreferrer';

		var linkLabel = document.createElement('span');
		linkLabel.textContent = 'Self-host Miru';
		link.appendChild(linkLabel);

		var svgNS = 'http://www.w3.org/2000/svg';
		var svg = document.createElementNS(svgNS, 'svg');
		svg.setAttribute('viewBox', '0 0 24 24');
		svg.setAttribute('fill', 'none');
		svg.setAttribute('stroke', 'currentColor');
		svg.setAttribute('stroke-width', '2');
		svg.setAttribute('stroke-linecap', 'round');
		svg.setAttribute('stroke-linejoin', 'round');
		svg.setAttribute('aria-hidden', 'true');
		svg.setAttribute('class', 'miru-demo-banner__icon');

		var paths = [
			'M15 3h6v6',
			'M10 14 21 3',
			'M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6'
		];
		for (var i = 0; i < paths.length; i++) {
			var p = document.createElementNS(svgNS, 'path');
			p.setAttribute('d', paths[i]);
			svg.appendChild(p);
		}
		link.appendChild(svg);

		inner.appendChild(left);
		inner.appendChild(link);
		banner.appendChild(inner);
		return banner;
	}

	function ensureBannerMounted() {
		var main = document.getElementById('main-content');
		var existing = document.getElementById(BANNER_ID);
		if (main && main.parentElement) {
			if (existing) {
				if (existing.parentElement !== main.parentElement || existing.nextElementSibling !== main) {
					main.parentElement.insertBefore(existing, main);
				}
				return;
			}
			main.parentElement.insertBefore(createBanner(), main);
			return;
		}
		if (!existing && document.body) {
			document.body.insertBefore(createBanner(), document.body.firstChild);
		}
	}

	function disableFileUploads() {
		var inputs = document.querySelectorAll('input[type="file"]');
		for (var i = 0; i < inputs.length; i++) {
			var input = inputs[i];
			if (!input.disabled) {
				input.disabled = true;
			}
			if (input.getAttribute('title') !== UPLOAD_TOOLTIP) {
				input.setAttribute('title', UPLOAD_TOOLTIP);
			}
			var label = input.closest('label');
			if (label && label.getAttribute('data-miru-demo-upload-disabled') !== 'true') {
				label.setAttribute('data-miru-demo-upload-disabled', 'true');
				label.setAttribute('title', UPLOAD_TOOLTIP);
			}
		}
	}

	var scheduled = false;
	function syncOverlay() {
		scheduled = false;
		ensureBannerMounted();
		disableFileUploads();
	}

	function scheduleSync() {
		if (scheduled) return;
		scheduled = true;
		if (typeof window.requestAnimationFrame === 'function') {
			window.requestAnimationFrame(syncOverlay);
		} else {
			setTimeout(syncOverlay, 16);
		}
	}

	function init() {
		syncOverlay();
		if (typeof MutationObserver === 'function' && document.body) {
			var observer = new MutationObserver(scheduleSync);
			observer.observe(document.body, { childList: true, subtree: true });
		}
		document.addEventListener(
			'drop',
			function (event) {
				if (event.dataTransfer && event.dataTransfer.files && event.dataTransfer.files.length > 0) {
					event.preventDefault();
					event.stopPropagation();
				}
			},
			true
		);
	}

	if (document.readyState === 'loading') {
		document.addEventListener('DOMContentLoaded', init, { once: true });
	} else {
		init();
	}
})();
