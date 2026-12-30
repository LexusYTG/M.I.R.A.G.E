package com.lexus.m.i.r.a.g.e;

import android.content.Context;
import java.util.HashMap;
import java.util.Map;

/** Traducciones. La clave es el texto en español. Orden: es, en, pt, de, ru, zh, hi. */
final class Idioma {
    private static final String[] BANDERAS = {"🇪🇸", "🇬🇧", "🇧🇷", "🇩🇪", "🇷🇺", "🇨🇳", "🇮🇳"};
    private static final Map<String, String[]> TEXTOS = new HashMap<>();
    private static int actual;

    private static void add(String... t) { TEXTOS.put(t[0], t); }

    static {
        add("Elegí un juego  ›", "Choose a game  ›", "Escolha um jogo  ›", "Spiel wählen  ›", "Выберите игру  ›", "选择游戏  ›", "गेम चुनें  ›");
        add("Tocá para ver tus apps", "Tap to see your apps", "Toque para ver seus apps", "Tippen, um Apps zu sehen", "Нажмите, чтобы увидеть приложения", "点按查看应用", "अपने ऐप देखने के लिए टैप करें");
        add("‹  Elegí un juego", "‹  Choose a game", "‹  Escolha um jogo", "‹  Spiel wählen", "‹  Выберите игру", "‹  选择游戏", "‹  गेम चुनें");
        add("Iniciá Shizuku para continuar", "Start Shizuku to continue", "Inicie o Shizuku para continuar", "Starte Shizuku, um fortzufahren", "Запустите Shizuku, чтобы продолжить", "请启动 Shizuku 以继续", "जारी रखने के लिए Shizuku शुरू करें");
        add("Shizuku listo", "Shizuku ready", "Shizuku pronto", "Shizuku bereit", "Shizuku готов", "Shizuku 已就绪", "Shizuku तैयार है");
        add("Tocá para dar permiso", "Tap to grant permission", "Toque para dar permissão", "Tippen, um Zugriff zu erlauben", "Нажмите, чтобы дать разрешение", "点按授予权限", "अनुमति देने के लिए टैप करें");
        add("Juego", "Game", "Jogo", "Spiel", "Игра", "游戏", "गेम");
        add("Vertical", "Portrait", "Vertical", "Hochformat", "Портрет", "竖屏", "पोर्ट्रेट");
        add("Horizontal", "Landscape", "Horizontal", "Querformat", "Альбом", "横屏", "लैंडस्केप");
        add("Fotogramas", "Frames", "Quadros", "Bilder", "Кадры", "帧生成", "फ़्रेम");
        add("Apagado", "Off", "Desligado", "Aus", "Выкл.", "关闭", "बंद");
        add("Adaptativo", "Adaptive", "Adaptativo", "Adaptiv", "Адаптивный", "自适应", "अनुकूली");
        add("Objetivo", "Target", "Meta", "Ziel", "Цель", "目标", "लक्ष्य");
        add("Se muestran solo los fotogramas del juego.", "Only the game's own frames are shown.", "Só os quadros do jogo são exibidos.", "Es werden nur die Bilder des Spiels gezeigt.", "Показываются только кадры самой игры.", "只显示游戏本身的画面。", "सिर्फ़ गेम के अपने फ़्रेम दिखाए जाते हैं।");
        add("Multiplica los FPS del juego según lo que admita la pantalla.", "Multiplies the game's FPS as far as the screen allows.", "Multiplica o FPS do jogo até onde a tela permitir.", "Vervielfacht die FPS des Spiels, soweit das Display es zulässt.", "Умножает FPS игры, насколько позволяет экран.", "在屏幕允许的范围内成倍提高游戏帧率。", "स्क्रीन जितना संभाल सके, उतना गेम के FPS को गुणा करता है।");
        add("Multiplicador máximo", "Max multiplier", "Multiplicador máximo", "Max. Faktor", "Макс. множитель", "最大倍数", "अधिकतम गुणक");
        add("Objetivo: %d fps", "Target: %d fps", "Meta: %d fps", "Ziel: %d fps", "Цель: %d fps", "目标：%d fps", "लक्ष्य: %d fps");
        add("Genera los fotogramas que falten para llegar, vaya a lo que vaya el juego.", "Generates the missing frames to get there, however fast the game runs.", "Gera os quadros que faltarem para chegar lá, não importa a quanto o jogo rode.", "Erzeugt die fehlenden Bilder bis zum Ziel, egal wie schnell das Spiel läuft.", "Создаёт недостающие кадры до цели при любой скорости игры.", "无论游戏帧率多少，都会补帧到目标值。", "गेम की रफ़्तार चाहे जो हो, लक्ष्य तक के बाकी फ़्रेम बनाता है।");
        add("Calidad del movimiento", "Motion quality", "Qualidade do movimento", "Bewegungsqualität", "Качество движения", "运动质量", "मोशन गुणवत्ता");
        add("Rápida", "Fast", "Rápida", "Schnell", "Быстрое", "快速", "तेज़");
        add("Alta", "High", "Alta", "Hoch", "Высокое", "高", "उच्च");
        add("Imagen", "Image", "Imagem", "Bild", "Изображение", "画面", "छवि");
        add("Reescalado", "Upscaling", "Redimensionamento", "Hochskalierung", "Масштабирование", "画面放大", "अपस्केलिंग");
        add("Activado", "On", "Ligado", "An", "Вкл.", "开启", "चालू");
        add("Filtro", "Filter", "Filtro", "Filter", "Фильтр", "滤镜", "फ़िल्टर");
        add("Bilineal", "Bilinear", "Bilinear", "Bilinear", "Билинейный", "双线性", "बाइलीनियर");
        add("Resolución de render", "Render resolution", "Resolução de renderização", "Renderauflösung", "Разрешение рендера", "渲染分辨率", "रेंडर रिज़ॉल्यूशन");
        add("por eje", "per axis", "por eixo", "pro Achse", "по каждой оси", "每轴", "प्रति अक्ष");
        add("Contador de FPS", "FPS counter", "Contador de FPS", "FPS-Anzeige", "Счётчик FPS", "帧率显示", "FPS काउंटर");
        add("Oculto", "Hidden", "Oculto", "Aus", "Скрыт", "隐藏", "छिपा");
        add("Visible", "Visible", "Visível", "An", "Виден", "显示", "दिखाएँ");
        add("Generar antes de reescalar", "Generate before upscaling", "Gerar antes de redimensionar", "Vor dem Hochskalieren erzeugen", "Генерация до масштабирования", "放大前生成帧", "अपस्केलिंग से पहले जनरेट करें");
        add("No se recomienda usar con EASU", "Not recommended with EASU", "Não recomendado com EASU", "Mit EASU nicht empfohlen", "Не рекомендуется с EASU", "不建议与 EASU 一起使用", "EASU के साथ इस्तेमाल की सलाह नहीं दी जाती");
        add("Pista del dedo (experimental)", "Finger hint (experimental)", "Pista do dedo (experimental)", "Finger-Hinweis (experimentell)", "Подсказка пальца (эксперимент)", "手指提示（实验性）", "उंगली का संकेत (प्रायोगिक)");
        add("Sin generación", "No generation", "Sem geração", "Ohne Erzeugung", "Без генерации", "不生成帧", "बिना जनरेशन");
        add("Multiplicador", "Multiplier", "Multiplicador", "Multiplikator", "Множитель", "倍数", "गुणक");
        add("Mezcla simple", "Simple blend", "Mistura simples", "Einfaches Überblenden", "Простое смешивание", "简单混合", "साधारण मिश्रण");
        add("Todas las combinaciones", "All combinations", "Todas as combinações", "Alle Kombinationen", "Все комбинации", "所有组合", "सभी संयोजन");
        add("Detener", "Stop", "Parar", "Stopp", "Стоп", "停止", "रोकें");
        add("Copiar resultados", "Copy results", "Copiar resultados", "Ergebnisse kopieren", "Копировать результаты", "复制结果", "नतीजे कॉपी करें");
        add("Copiado", "Copied", "Copiado", "Kopiert", "Скопировано", "已复制", "कॉपी हो गया");
        add("Techo de procesamiento: sin juego ni vsync.", "Processing ceiling: no game, no vsync.", "Teto de processamento: sem jogo nem vsync.", "Verarbeitungsgrenze: ohne Spiel und VSync.", "Предел обработки: без игры и vsync.", "处理上限：不含游戏和垂直同步。", "प्रोसेसिंग की सीमा: बिना गेम और vsync के।");
        add("Generando se mide x2: la mitad son frames del juego.", "Generation is measured at x2: half are game frames.", "A geração é medida em x2: metade são quadros do jogo.", "Erzeugung wird mit x2 gemessen: die Hälfte sind Spielbilder.", "Генерация измеряется при x2: половина — кадры игры.", "生成按 x2 测量：一半是游戏帧。", "जनरेशन x2 पर मापा जाता है: आधे गेम के फ़्रेम हैं।");
        add("Bilineal sale en la resolución de render.", "Bilinear outputs at render resolution.", "Bilinear sai na resolução de renderização.", "Bilinear gibt in Renderauflösung aus.", "Билинейный выводит в разрешении рендера.", "双线性按渲染分辨率输出。", "बाइलीनियर रेंडर रिज़ॉल्यूशन पर आउटपुट देता है।");
        add("Iniciar", "Start", "Iniciar", "Starten", "Старт", "开始", "शुरू करें");
        add("Falló un filtro de video", "A video filter failed", "Um filtro de vídeo falhou", "Ein Videofilter ist fehlgeschlagen", "Сбой видеофильтра", "视频滤镜出错", "वीडियो फ़िल्टर विफल हुआ");
        add("No se pudo crear la pantalla virtual: ", "Could not create the virtual display: ", "Não foi possível criar a tela virtual: ", "Virtuelles Display konnte nicht erstellt werden: ", "Не удалось создать виртуальный экран: ", "无法创建虚拟屏幕：", "वर्चुअल डिस्प्ले नहीं बन सका: ");
        add("Atrás otra vez para salir", "Press back again to exit", "Volte novamente para sair", "Zum Beenden erneut zurück", "Нажмите «Назад» ещё раз для выхода", "再按一次返回退出", "बाहर निकलने के लिए फिर से बैक दबाएँ");
        add("juego %.0f → salida %.0f fps · panel %.0f Hz", "game %.0f → output %.0f fps · panel %.0f Hz", "jogo %.0f → saída %.0f fps · tela %.0f Hz", "Spiel %.0f → Ausgabe %.0f fps · Display %.0f Hz", "игра %.0f → вывод %.0f fps · экран %.0f Гц", "游戏 %.0f → 输出 %.0f fps · 屏幕 %.0f Hz", "गेम %.0f → आउटपुट %.0f fps · पैनल %.0f Hz");
        add(" · objetivo %d", " · target %d", " · meta %d", " · Ziel %d", " · цель %d", " · 目标 %d", " · लक्ष्य %d");
        add(" · sin generar", " · not generating", " · sem gerar", " · keine Erzeugung", " · без генерации", " · 未生成", " · जनरेशन नहीं");
        add("A mano", "Manual", "Manual", "Manuell", "Вручную", "手动", "मैनुअल");
        add("Empezar a aprender", "Start learning", "Começar a aprender", "Lernen starten", "Начать обучение", "开始学习时间", "सीखना शुरू करें");
        add("Duración del aprendizaje", "Learning duration", "Duração do aprendizado", "Lerndauer", "Длительность обучения", "学习时长", "सीखने की अवधि");
        add("Corta", "Short", "Curta", "Kurz", "Короткая", "短", "छोटी");
        add("Agresividad", "Aggressiveness", "Agressividade", "Aggressivität", "Агрессивность", "激进程度", "आक्रामकता");
        add("Aprender de nuevo", "Learn again", "Aprender de novo", "Neu lernen", "Обучить заново", "重新学习", "फिर से सीखें");
        add("Aprendiendo %d %% · mantené para terminar", "Learning %d %% · hold to finish", "Aprendendo %d %% · segure para terminar", "Lernt %d %% · halten zum Beenden", "Обучение %d %% · удерживайте, чтобы закончить", "学习中 %d %% · 长按结束", "सीख रहा है %d %% · खत्म करने के लिए दबाए रखें");
        add("Aprendiendo %d:%02d · mantené para terminar", "Learning %d:%02d · hold to finish", "Aprendendo %d:%02d · segure para terminar", "Lernt %d:%02d · halten zum Beenden", "Обучение %d:%02d · удерживайте, чтобы закончить", "学习中 %d:%02d · 长按结束", "सीख रहा है %d:%02d · खत्म करने के लिए दबाए रखें");
        add("Modelo x%d · %s muestras", "Model x%d · %s samples", "Modelo x%d · %s amostras", "Modell x%d · %s Proben", "Модель x%d · образцов: %s", "模型 x%d · %s 个样本", "मॉडल x%d · %s नमूने");
        add("Exportar perfil", "Export profile", "Exportar perfil", "Profil exportieren", "Экспорт профиля", "导出配置", "प्रोफ़ाइल निर्यात");
        add("Importar perfil", "Import profile", "Importar perfil", "Profil importieren", "Импорт профиля", "导入配置", "प्रोफ़ाइल आयात");
        add("Este juego todavía no tiene un perfil entrenado", "This game has no trained profile yet", "Este jogo ainda não tem um perfil treinado", "Dieses Spiel hat noch kein trainiertes Profil", "У этой игры ещё нет обученного профиля", "此游戏还没有训练好的配置", "इस गेम की अभी कोई प्रशिक्षित प्रोफ़ाइल नहीं है");
        add("Perfil exportado", "Profile exported", "Perfil exportado", "Profil exportiert", "Профиль экспортирован", "配置已导出", "प्रोफ़ाइल निर्यात हुई");
        add("Perfil importado: %s", "Profile imported: %s", "Perfil importado: %s", "Profil importiert: %s", "Профиль импортирован: %s", "已导入配置：%s", "प्रोफ़ाइल आयात हुई: %s");
        add("Ese archivo no es un perfil de GFFP", "That file is not a GFFP profile", "Esse arquivo não é um perfil GFFP", "Diese Datei ist kein GFFP-Profil", "Это не профиль GFFP", "该文件不是 GFFP 配置", "यह फ़ाइल GFFP प्रोफ़ाइल नहीं है");
        add("No se pudo usar el archivo: ", "Could not use the file: ", "Não foi possível usar o arquivo: ", "Datei nicht verwendbar: ", "Не удалось использовать файл: ", "无法使用该文件：", "फ़ाइल उपयोग नहीं हो सकी: ");
        add("Tocá para aprender", "Tap to learn", "Toque para aprender", "Zum Lernen tippen", "Нажмите для обучения", "点按开始学习", "सीखने के लिए टैप करें");
        add("Aprende en %d s · tocá para empezar", "Learning in %d s · tap to start", "Aprende em %d s · toque para começar", "Lernt in %d s · zum Starten tippen", "Обучение через %d с · нажмите, чтобы начать", "%d 秒后学习 · 点按立即开始", "%d से. में सीखेगा · शुरू करने के लिए टैप करें");
        add("GFFP entrenamiento", "GFFP training", "Treino GFFP", "GFFP-Training", "Обучение GFFP", "GFFP 训练", "GFFP प्रशिक्षण");
        add("GFFP máximo", "GFFP maximum", "GFFP máximo", "GFFP Maximum", "GFFP максимум", "GFFP 极限", "GFFP अधिकतम");
        add("Recorrido fijo de 15 s: cuentan los frames entregados.", "Fixed 15 s route: delivered frames count.", "Percurso fixo de 15 s: contam os quadros entregues.", "Feste 15-s-Strecke: gelieferte Bilder zählen.", "Маршрут 15 с: считаются выданные кадры.", "固定 15 秒路线：统计实际输出帧数。", "15 से. का तय रास्ता: दिए गए फ़्रेम गिने जाते हैं।");
        add("GFFP: el juego va a 15 fps y predice el resto.", "GFFP: the game runs at 15 fps, the rest is predicted.", "GFFP: o jogo roda a 15 fps e o resto é previsto.", "GFFP: Spiel mit 15 fps, der Rest wird vorhergesagt.", "GFFP: игра 15 fps, остальное предсказывается.", "GFFP：游戏 15 fps，其余帧为预测。", "GFFP: गेम 15 fps पर, बाकी पूर्वानुमान।");
        add("GFFP (predicción)", "GFFP (prediction)", "GFFP (predição)", "GFFP (Vorhersage)", "GFFP (предсказание)", "GFFP（帧预测）", "GFFP (पूर्वानुमान)");
        add("Predecir hasta %d fps", "Predict up to %d fps", "Prever até %d fps", "Vorhersagen bis %d fps", "Предсказывать до %d fps", "预测补帧至 %d fps", "%d fps तक पूर्वानुमान");
        add("Al principio aprende cada juego mostrando mezcla simple: movete y girá la cámara.", "At first it learns each game while showing a simple blend: move around and turn the camera.", "No começo aprende cada jogo mostrando mistura simples: ande e gire a câmera.", "Anfangs lernt es jedes Spiel mit einfachem Überblenden: Beweg dich und dreh die Kamera.", "Сначала изучает каждую игру с простым смешиванием: двигайтесь и вращайте камеру.", "开始时会以简单混合画面学习每款游戏：请移动并转动视角。", "शुरू में साधारण मिश्रण दिखाते हुए हर गेम सीखता है: चलें और कैमरा घुमाएँ।");
        add(" · GFFP aprendiendo %d %%", " · GFFP learning %d %%", " · GFFP aprendendo %d %%", " · GFFP lernt %d %%", " · GFFP учится %d %%", " · GFFP 学习中 %d %%", " · GFFP सीख रहा है %d %%");
        add("GFFP ya aprendió este juego: empieza a predecir", "GFFP has learned this game: prediction starts", "O GFFP aprendeu este jogo: começa a prever", "GFFP hat dieses Spiel gelernt: Vorhersage beginnt", "GFFP изучил эту игру: начинается предсказание", "GFFP 已学会这款游戏：开始预测", "GFFP ने यह गेम सीख लिया: पूर्वानुमान शुरू");
    }

    static void cargar(Context c) {
        actual = c.getSharedPreferences("idioma", Context.MODE_PRIVATE).getInt("i", 0);
    }

    static void siguiente(Context c) {
        actual = (actual + 1) % BANDERAS.length;
        c.getSharedPreferences("idioma", Context.MODE_PRIVATE).edit().putInt("i", actual).apply();
    }

    static String bandera() { return BANDERAS[actual]; }

    static String t(String es) {
        String[] v = TEXTOS.get(es);
        return v == null ? es : v[actual];
    }
}
