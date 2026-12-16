package com.yemusic.tvstarguard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

private enum class Screen { HOME, INSTRUCTIONS, PLAYING, PAUSED, RESULT }

private class Bullet(var x: Float = 0f, var y: Float = 0f, var vy: Float = 0f, var active: Boolean = false)
private class Enemy(var x: Float = 0f, var y: Float = 0f, var r: Float = 25f, var vy: Float = 0f, var hp: Int = 1, var active: Boolean = false, var shotTimer: Float = 2f)
private class Explosion(var x: Float = 0f, var y: Float = 0f, var age: Float = 0f, var active: Boolean = false)
private class Star(var x: Float, var y: Float, var speed: Float, var radius: Float)

class StarGuardView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, Runnable {
    companion object {
        private const val W = 1920f
        private const val H = 1080f
        private const val FRAME_MS = 16L
        private const val PREFS = "star_guard_prefs"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Volatile private var running = false
    @Volatile private var lifecyclePaused = false
    private var gameThread: Thread? = null
    private val lock = Any()

    private var screen = Screen.HOME
    private var focus = 0
    private var soundOn = prefs.getBoolean("sound", true)
    private var bestScore = prefs.getInt("best", 0)
    private var score = 0
    private var kills = 0
    private var lives = 3
    private var level = 1
    private var playerX = W / 2f
    private var leftHeld = false
    private var rightHeld = false
    private var fireHeld = false
    private var fireCooldown = 0f
    private var spawnTimer = 0f
    private var invincible = 0f
    private var resultSaved = false

    private val bullets = Array(90) { Bullet() }
    private val enemyBullets = Array(70) { Bullet() }
    private val enemies = Array(32) { Enemy() }
    private val explosions = Array(28) { Explosion() }
    private val stars = Array(110) {
        Star(Random.nextFloat() * W, Random.nextFloat() * H, 35f + Random.nextFloat() * 130f, 1f + Random.nextFloat() * 3f)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val path = Path()
    private val rect = RectF()
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        holder.addCallback(this)
        keepScreenOn = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        startThread()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(lock) { calculateViewport(width, height) }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopThread()
    }

    private fun calculateViewport(width: Int, height: Int) {
        scale = min(width / W, height / H)
        offsetX = (width - W * scale) / 2f
        offsetY = (height - H * scale) / 2f
    }

    private fun startThread() {
        if (running) return
        running = true
        gameThread = Thread(this, "StarGuard-GameLoop").also { it.start() }
    }

    private fun stopThread() {
        running = false
        try { gameThread?.join(700) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        gameThread = null
    }

    override fun run() {
        var last = System.nanoTime()
        while (running) {
            val now = System.nanoTime()
            val dt = min((now - last) / 1_000_000_000f, 0.05f)
            last = now
            if (!lifecyclePaused) synchronized(lock) {
                if (screen == Screen.PLAYING) updateGame(dt)
                updateStars(dt)
            }
            drawFrame()
            val elapsed = (System.nanoTime() - now) / 1_000_000L
            val sleep = FRAME_MS - elapsed
            if (sleep > 0) try { Thread.sleep(sleep) } catch (_: InterruptedException) { }
        }
    }

    private fun updateStars(dt: Float) {
        stars.forEach {
            it.y += it.speed * dt
            if (it.y > H) { it.y = 0f; it.x = Random.nextFloat() * W }
        }
    }

    private fun updateGame(dt: Float) {
        val moveSpeed = 760f
        if (leftHeld) playerX -= moveSpeed * dt
        if (rightHeld) playerX += moveSpeed * dt
        playerX = playerX.coerceIn(75f, W - 75f)

        fireCooldown -= dt
        if (fireHeld && fireCooldown <= 0f) {
            spawnBullet(bullets, playerX, H - 155f, -930f)
            fireCooldown = 0.18f
        }

        spawnTimer -= dt
        val spawnInterval = max(0.34f, 1.15f - level * 0.075f)
        if (spawnTimer <= 0f) {
            spawnEnemy()
            spawnTimer = spawnInterval * (0.75f + Random.nextFloat() * 0.5f)
        }

        bullets.forEach { b ->
            if (!b.active) return@forEach
            b.y += b.vy * dt
            if (b.y < -30f) b.active = false
        }
        enemyBullets.forEach { b ->
            if (!b.active) return@forEach
            b.y += b.vy * dt
            if (b.y > H + 30f) b.active = false
            else if (invincible <= 0f && distanceSq(b.x, b.y, playerX, H - 115f) < 52f * 52f) {
                b.active = false
                damagePlayer()
            }
        }

        enemies.forEach { e ->
            if (!e.active) return@forEach
            e.y += e.vy * dt
            e.shotTimer -= dt
            if (e.shotTimer <= 0f) {
                spawnBullet(enemyBullets, e.x, e.y + e.r, 360f + level * 20f)
                e.shotTimer = max(0.9f, 2.5f - level * 0.12f) + Random.nextFloat() * 0.7f
            }
            if (e.y > H - 70f) {
                e.active = false
                damagePlayer()
            }
        }

        // Player bullets versus enemies.
        bullets.filter { it.active }.forEach { b ->
            val hit = enemies.firstOrNull { e -> e.active && distanceSq(b.x, b.y, e.x, e.y) < (e.r + 12f) * (e.r + 12f) }
            if (hit != null) {
                b.active = false
                hit.active = false
                addExplosion(hit.x, hit.y)
                score += 100
                kills++
                if (kills % 8 == 0) level++
            }
        }

        explosions.forEach {
            if (it.active) {
                it.age += dt
                if (it.age > 0.42f) it.active = false
            }
        }
        if (invincible > 0f) invincible -= dt
    }

    private fun spawnEnemy() {
        val e = enemies.firstOrNull { !it.active } ?: return
        e.x = 90f + Random.nextFloat() * (W - 180f)
        e.y = -45f
        e.r = 24f + Random.nextFloat() * 12f
        e.vy = 150f + level * 24f + Random.nextFloat() * 60f
        e.hp = 1
        e.shotTimer = 1.3f + Random.nextFloat() * 1.8f
        e.active = true
    }

    private fun spawnBullet(pool: Array<Bullet>, x: Float, y: Float, vy: Float) {
        val b = pool.firstOrNull { !it.active } ?: return
        b.x = x; b.y = y; b.vy = vy; b.active = true
    }

    private fun addExplosion(x: Float, y: Float) {
        val ex = explosions.firstOrNull { !it.active } ?: return
        ex.x = x; ex.y = y; ex.age = 0f; ex.active = true
    }

    private fun distanceSq(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2; val dy = y1 - y2
        return dx * dx + dy * dy
    }

    private fun damagePlayer() {
        if (invincible > 0f || screen != Screen.PLAYING) return
        lives--
        invincible = 1.45f
        if (lives <= 0) finishGame()
    }

    private fun finishGame() {
        screen = Screen.RESULT
        leftHeld = false; rightHeld = false; fireHeld = false
        if (!resultSaved) {
            if (score > bestScore) {
                bestScore = score
                prefs.edit().putInt("best", bestScore).apply()
            }
            resultSaved = true
        }
        focus = 0
    }

    private fun resetGame() {
        score = 0; kills = 0; lives = 3; level = 1
        playerX = W / 2f; fireCooldown = 0f; spawnTimer = 0.6f; invincible = 0f
        resultSaved = false
        bullets.forEach { it.active = false }
        enemyBullets.forEach { it.active = false }
        enemies.forEach { it.active = false }
        explosions.forEach { it.active = false }
        leftHeld = false; rightHeld = false; fireHeld = false
        screen = Screen.PLAYING
        focus = 0
    }

    private fun drawFrame() {
        if (!holder.surface.isValid) return
        var canvas: Canvas? = null
        try {
            canvas = holder.lockCanvas() ?: return
            synchronized(lock) {
                canvas.drawColor(Color.rgb(3, 7, 24))
                canvas.save()
                canvas.translate(offsetX, offsetY)
                canvas.scale(scale, scale)
                drawSpace(canvas)
                when (screen) {
                    Screen.HOME -> drawHome(canvas)
                    Screen.INSTRUCTIONS -> drawInstructions(canvas)
                    Screen.PLAYING -> drawGame(canvas)
                    Screen.PAUSED -> { drawGame(canvas); drawOverlay(canvas, "游戏暂停", listOf("继续游戏", "重新开始", "返回主菜单")) }
                    Screen.RESULT -> drawResult(canvas)
                }
                canvas.restore()
            }
        } catch (_: Exception) {
        } finally {
            if (canvas != null) try { holder.unlockCanvasAndPost(canvas) } catch (_: Exception) { }
        }
    }

    private fun drawSpace(c: Canvas) {
        stars.forEach {
            paint.color = if (it.radius > 2.5f) Color.rgb(110, 190, 255) else Color.rgb(70, 115, 175)
            paint.alpha = 110 + (it.radius * 35).toInt().coerceIn(0, 120)
            c.drawCircle(it.x, it.y, it.radius, paint)
        }
        paint.alpha = 255
        paint.color = Color.rgb(18, 38, 85)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f
        c.drawCircle(1550f, 250f, 180f, paint)
        c.drawCircle(1550f, 250f, 195f, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawHome(c: Canvas) {
        drawText(c, "电视星际守卫", 960f, 235f, 92f, Color.WHITE, true)
        drawText(c, "TV  STAR  GUARD", 960f, 305f, 30f, Color.rgb(80, 220, 255))
        drawShip(c, 960f, 430f, 1.4f, false)
        drawButton(c, "开始游戏", 690f, 545f, 540f, 90f, 0)
        drawButton(c, "游戏说明", 690f, 665f, 540f, 80f, 1)
        drawButton(c, "音效：${if (soundOn) "开" else "关"}", 690f, 775f, 540f, 80f, 2)
        drawText(c, "最高分  $bestScore", 960f, 930f, 36f, Color.rgb(255, 218, 105))
        drawText(c, "遥控器：← → 移动   OK 射击   返回 暂停/返回", 960f, 1000f, 25f, Color.LTGRAY)
    }

    private fun drawInstructions(c: Canvas) {
        drawText(c, "游戏说明", 960f, 235f, 78f, Color.WHITE, true)
        drawText(c, "← / →   控制飞船左右移动", 960f, 410f, 42f, Color.rgb(110, 225, 255))
        drawText(c, "按住 OK / 确认键   连续发射子弹", 960f, 500f, 42f, Color.WHITE)
        drawText(c, "敌人会向下移动并发射弹幕，击落敌人获得分数", 960f, 590f, 34f, Color.LTGRAY)
        drawText(c, "每击杀 8 个敌人提升一关；生命归零则游戏结束", 960f, 660f, 34f, Color.LTGRAY)
        drawText(c, "返回键或游戏中按 ↑ 可暂停", 960f, 730f, 34f, Color.LTGRAY)
        drawButton(c, "返回主菜单", 690f, 830f, 540f, 85f, 0)
    }

    private fun drawGame(c: Canvas) {
        bullets.forEach { if (it.active) {
            paint.color = Color.rgb(255, 235, 90)
            c.drawRoundRect(it.x - 6f, it.y - 22f, it.x + 6f, it.y + 22f, 6f, 6f, paint)
        } }
        enemyBullets.forEach { if (it.active) {
            paint.color = Color.rgb(255, 100, 90)
            c.drawCircle(it.x, it.y, 9f, paint)
        } }
        enemies.forEach { if (it.active) drawEnemy(c, it) }
        explosions.forEach { ex ->
            if (ex.active) {
                val p = ex.age / 0.42f
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 7f * (1f - p) + 1f
                paint.color = Color.rgb(255, (190 * (1f - p)).toInt().coerceIn(0, 255), 70)
                c.drawCircle(ex.x, ex.y, 16f + p * 62f, paint)
                paint.style = Paint.Style.FILL
            }
        }
        if (invincible <= 0f || (invincible * 12).toInt() % 2 == 0) drawShip(c, playerX, H - 115f, 1f, true)
        drawText(c, "得分  $score", 180f, 78f, 38f, Color.WHITE, true, Paint.Align.LEFT)
        drawText(c, "生命  ${"♥ ".repeat(lives)}", 590f, 78f, 38f, Color.rgb(255, 105, 120), true)
        drawText(c, "关卡  $level", 1320f, 78f, 38f, Color.rgb(100, 225, 255), true)
        drawButton(c, "Ⅱ 暂停", 1640f, 32f, 210f, 66f, -1, compact = true)
    }

    private fun drawEnemy(c: Canvas, e: Enemy) {
        paint.color = Color.rgb(245, 75, 95)
        path.reset()
        path.moveTo(e.x, e.y + e.r)
        path.lineTo(e.x - e.r, e.y - e.r * 0.65f)
        path.lineTo(e.x, e.y - e.r * 0.25f)
        path.lineTo(e.x + e.r, e.y - e.r * 0.65f)
        path.close()
        c.drawPath(path, paint)
        paint.color = Color.rgb(255, 180, 85)
        c.drawCircle(e.x, e.y - 3f, 6f, paint)
    }

    private fun drawShip(c: Canvas, x: Float, y: Float, s: Float, glow: Boolean) {
        if (glow) {
            paint.color = Color.argb(65, 0, 210, 255)
            c.drawCircle(x, y, 62f * s, paint)
        }
        path.reset()
        path.moveTo(x, y - 54f * s)
        path.lineTo(x - 47f * s, y + 40f * s)
        path.lineTo(x - 12f * s, y + 28f * s)
        path.lineTo(x, y + 49f * s)
        path.lineTo(x + 12f * s, y + 28f * s)
        path.lineTo(x + 47f * s, y + 40f * s)
        path.close()
        paint.color = Color.rgb(65, 220, 255)
        c.drawPath(path, paint)
        paint.color = Color.WHITE
        c.drawOval(x - 10f * s, y - 22f * s, x + 10f * s, y + 12f * s, paint)
        paint.color = Color.rgb(255, 190, 70)
        c.drawCircle(x, y + 39f * s, 7f * s, paint)
    }

    private fun drawPauseButton(c: Canvas) = Unit

    private fun drawResult(c: Canvas) {
        drawText(c, "任务结束", 960f, 250f, 82f, Color.WHITE, true)
        drawText(c, "本局得分：$score", 960f, 390f, 48f, Color.rgb(255, 220, 100), true)
        drawText(c, "最高分：$bestScore       击杀数量：$kills       到达关卡：$level", 960f, 475f, 34f, Color.LTGRAY)
        drawButton(c, "重新开始", 690f, 610f, 540f, 85f, 0)
        drawButton(c, "返回主菜单", 690f, 730f, 540f, 85f, 1)
    }

    private fun drawOverlay(c: Canvas, title: String, labels: List<String>) {
        paint.color = Color.argb(190, 0, 4, 20)
        c.drawRect(0f, 0f, W, H, paint)
        drawText(c, title, 960f, 300f, 76f, Color.WHITE, true)
        labels.forEachIndexed { i, label ->
            drawButton(c, label, 690f, 420f + i * 125f, 540f, 86f, i)
        }
    }

    private fun drawButton(c: Canvas, label: String, x: Float, y: Float, w: Float, h: Float, index: Int, compact: Boolean = false) {
        rect.set(x, y, x + w, y + h)
        val selected = index >= 0 && focus == index
        paint.color = if (selected) Color.rgb(12, 105, 150) else Color.rgb(14, 35, 70)
        c.drawRoundRect(rect, 18f, 18f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (selected) 6f else 2f
        paint.color = if (selected) Color.rgb(120, 240, 255) else Color.rgb(55, 120, 170)
        c.drawRoundRect(rect, 18f, 18f, paint)
        paint.style = Paint.Style.FILL
        drawText(c, label, x + w / 2f, y + h / 2f + if (compact) 11f else 15f, if (compact) 29f else 38f, Color.WHITE, selected)
    }

    private fun drawText(c: Canvas, text: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false, align: Paint.Align = Paint.Align.CENTER) {
        paint.style = Paint.Style.FILL
        paint.textAlign = align
        paint.textSize = size
        paint.typeface = if (bold) android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
                         else android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        paint.color = color
        paint.alpha = 255
        c.drawText(text, x, y, paint)
        paint.textAlign = Paint.Align.CENTER
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent): Boolean = synchronized(lock) {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_A -> {
                if (screen == Screen.PLAYING) leftHeld = true else moveFocus(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_D -> {
                if (screen == Screen.PLAYING) rightHeld = true else moveFocus(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (screen == Screen.PLAYING) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP) { screen = Screen.PAUSED; focus = 0; fireHeld = false }
                } else moveFocus(if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (screen == Screen.PLAYING) fireHeld = true
                else if (event.repeatCount == 0) activateFocused()
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (screen == Screen.PLAYING) { screen = Screen.PAUSED; focus = 0; fireHeld = false }
                true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { handleBackLocked(); true }
            else -> false
        }
    }

    fun handleKeyUp(keyCode: Int, event: KeyEvent): Boolean = synchronized(lock) {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_A -> { leftHeld = false; true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_D -> { rightHeld = false; true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { fireHeld = false; true }
            else -> false
        }
    }

    private fun moveFocus(delta: Int) {
        val count = when (screen) {
            Screen.HOME -> 3
            Screen.PAUSED -> 3
            Screen.RESULT -> 2
            Screen.INSTRUCTIONS -> 1
            Screen.PLAYING -> 0
        }
        if (count > 0) focus = (focus + delta + count) % count
    }

    private fun activateFocused() {
        when (screen) {
            Screen.HOME -> when (focus) {
                0 -> resetGame()
                1 -> { screen = Screen.INSTRUCTIONS; focus = 0 }
                2 -> { soundOn = !soundOn; prefs.edit().putBoolean("sound", soundOn).apply() }
            }
            Screen.INSTRUCTIONS -> { screen = Screen.HOME; focus = 0 }
            Screen.PAUSED -> when (focus) {
                0 -> screen = Screen.PLAYING
                1 -> resetGame()
                2 -> { screen = Screen.HOME; focus = 0 }
            }
            Screen.RESULT -> when (focus) {
                0 -> resetGame()
                1 -> { screen = Screen.HOME; focus = 0 }
            }
            Screen.PLAYING -> fireHeld = true
        }
    }

    private fun handleBackLocked() {
        when (screen) {
            Screen.PLAYING -> { screen = Screen.PAUSED; focus = 0; fireHeld = false; leftHeld = false; rightHeld = false }
            Screen.PAUSED, Screen.INSTRUCTIONS -> { screen = Screen.HOME; focus = 0 }
            Screen.RESULT -> { screen = Screen.HOME; focus = 0 }
            Screen.HOME -> { /* Let Android handle a second back through Activity if desired. */ }
        }
    }

    fun handleBack() = synchronized(lock) { handleBackLocked() }

    fun pauseForLifecycle() = synchronized(lock) {
        lifecyclePaused = true
        if (screen == Screen.PLAYING) { screen = Screen.PAUSED; focus = 0 }
        leftHeld = false; rightHeld = false; fireHeld = false
    }

    fun resumeForLifecycle() { lifecyclePaused = false }

    fun release() {
        stopThread()
        leftHeld = false; rightHeld = false; fireHeld = false
    }
}
