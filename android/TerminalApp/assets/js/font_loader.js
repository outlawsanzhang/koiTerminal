(function() {
    window.TerminalApp_injectLocalFont = function(fontName, base64Data, format) {
        const cssFontName = fontName.replace(/[^a-zA-Z0-9_-]/g, "");
        const id = 'font-style-' + cssFontName;
        let style = document.getElementById(id);
        if (!style) {
            style = document.createElement('style');
            style.id = id;
            document.head.appendChild(style);
        }
        style.textContent = `
            @font-face {
                font-family: '${cssFontName}';
                src: url('data:font/${format};base64,${base64Data}');
                font-weight: normal;
                font-style: normal;
            }
        `;
        console.log(`[koiTerminal] Injected font face: ${cssFontName}`);
    };

    window.TerminalApp_loadFonts = async function(fontFamily) {
        if (window.term) {
            const cssFontName = fontFamily.replace(/[^a-zA-Z0-9_-]/g, "");
            window.term.options.fontFamily = `'${cssFontName}', monospace`;
            if (window.term.fit) {
                window.term.fit();
            } else {
                window.dispatchEvent(new Event('resize'));
            }
            console.log(`[koiTerminal] Set term.options.fontFamily to: ${cssFontName}`);
        }
    };
})();

