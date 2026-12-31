package app.doubao.wedged.webview

@ConsistentCopyVisibility
internal data class ViewportClearance private constructor(val top: Int, val bottom: Int) {
    companion object {
        fun clamped(top: Int, bottom: Int) = ViewportClearance(top.coerceIn(0, 160), bottom.coerceIn(0, 160))
    }

    fun css(): String {
        if (top == 0 && bottom == 0) return ""
        return ":root { --wedged-top-clearance: ${top}px; --wedged-bottom-clearance: ${bottom}px; " +
            "scroll-padding-top: ${top}px; scroll-padding-bottom: ${bottom}px; }"
    }

    // Keep the site's padding and paint both gaps inside its own background.
    // Use CSS Typed OM for the original inset. getComputedStyle().top returns
    // a used pixel value even when a fixed element is anchored only at bottom.
    fun script(): String = """
        (function install() {
          if (document.readyState === 'loading') {
            document.addEventListener('readystatechange', install, {once:true});
            return;
          }
          const body = document.body;
          if (!body) return;
          function spacer(id, height, first) {
            let node = document.getElementById(id);
            if (!height) {
              node?.remove();
              return;
            }
            if (!node) {
              node = document.createElement('div');
              node.id = id;
              node.setAttribute('aria-hidden', 'true');
              node.style.cssText = 'display:block;pointer-events:none;flex:none;background:transparent;margin:0;padding:0;border:0;';
            }
            node.style.height = height + 'px';
            if (first && node !== body.firstChild) body.prepend(node);
            if (!first && node !== body.lastChild) body.append(node);
          }
          spacer('__wedged_top_clearance__', $top, true);
          spacer('__wedged_bottom_clearance__', $bottom, false);

          // Once per document. Shrink/expand only updates the two variables.
          const key = Symbol.for('wedged.viewport');
          const css = '${css()}';
          if (document[key]) {
            document[key](css);
            return;
          }
          if (!css) return;
          const insets = new CSSStyleSheet();
          const anchors = new CSSStyleSheet();
          document.adoptedStyleSheets.push(insets, anchors);
          insets.replaceSync(css);

          function inNestedScroller(node) {
            for (let p = node.parentElement; p && p !== body; p = p.parentElement) {
              if (!['visible', 'clip'].includes(getComputedStyle(p).overflowY)) return true;
            }
            return false;
          }

          const attr = 'data-wedged-anchor';
          function clearAnchors() {
            anchors.replaceSync('');
            for (const node of body.querySelectorAll('[' + attr + ']')) node.removeAttribute(attr);
          }
          function scan() {
            // Read unmodified site values in one batch, then write the rules.
            clearAnchors();
            const edges = [];
            for (const node of body.querySelectorAll('*')) {
              const style = getComputedStyle(node);
              if (style.position !== 'fixed' && style.position !== 'sticky') continue;
              if (style.position === 'sticky' && inNestedScroller(node)) continue;
              const map = node.computedStyleMap();
              const top = map.get('top'), bottom = map.get('bottom');
              if (!top || !bottom) continue;
              const edge = top.value === 'auto' ? 'bottom' : 'top';
              const offset = edge === 'top' ? top : bottom;
              // Leave centered dialogs, full-screen overlays and offscreen drawers alone.
              if (top.value !== 'auto' && bottom.value !== 'auto') continue;
              if (offset.unit !== 'px' || offset.value < 0 || offset.value > 160) continue;
              const rect = node.getBoundingClientRect();
              if (!rect.height || rect.height > innerHeight / 2) continue;
              edges.push([node, edge, offset.value]);
            }
            const rules = edges.map(([node, edge, offset], i) => {
              node.setAttribute(attr, i);
              const safe = 'env(safe-area-inset-' + edge + ', 0px)';
              const gap = 'var(--wedged-' + edge + '-clearance, 0px)';
              return '[' + attr + '="' + i + '"]{' + edge + ':calc(' + gap +
                ' + max(0px, ' + offset + 'px - ' + safe + ')) !important}';
            });
            anchors.replaceSync(rules.join(''));
          }

          let timer;
          function resized() {
            // Let CSS media queries update immediately. Only rediscover
            // anchors after a width drag or rotation has finished.
            clearTimeout(timer);
            timer = setTimeout(scan, 120);
          }
          scan();
          window.addEventListener('resize', resized);
          document[key] = next => {
            insets.replaceSync(next);
            if (next) return;
            clearTimeout(timer);
            window.removeEventListener('resize', resized);
            clearAnchors();
            document.adoptedStyleSheets = document.adoptedStyleSheets.filter(s => s !== anchors && s !== insets);
            delete document[key];
          };
        })();
    """.trimIndent()
}
