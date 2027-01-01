package com.fossiles.fossilescorebackend.application.service.store;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StoreWebRulesTest {

    @Test
    void videosDeYoutubeYVimeoEnCualquierFormato() {
        String yt = "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ";
        assertThat(StoreWebRules.normalizeVideo("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10")).isEqualTo(yt);
        assertThat(StoreWebRules.normalizeVideo("https://youtu.be/dQw4w9WgXcQ")).isEqualTo(yt);
        assertThat(StoreWebRules.normalizeVideo("https://youtube.com/shorts/dQw4w9WgXcQ")).isEqualTo(yt);
        assertThat(StoreWebRules.normalizeVideo("<iframe src='//www.youtube.com/embed/dQw4w9WgXcQ'></iframe>")).isEqualTo(yt);
        assertThat(StoreWebRules.normalizeVideo("https://vimeo.com/76979871")).isEqualTo("https://player.vimeo.com/video/76979871");
        assertThat(StoreWebRules.normalizeVideo("  ")).isNull();
        assertThatThrownBy(() -> StoreWebRules.normalizeVideo("https://evil.com/embed/dQw4w9WgXcQ"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StoreWebRules.normalizeVideo("<iframe src=\"https://www.youtube.com.evil.com/embed/dQw4w9WgXcQ\"></iframe>"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enlacesYFotos() {
        assertThat(StoreWebRules.isLink("/damas/bolsos")).isTrue();
        assertThat(StoreWebRules.isLink("https://fossilescorp.com/x")).isTrue();
        assertThat(StoreWebRules.isLink("javascript:alert(1)")).isFalse();
        assertThat(StoreWebRules.isLink("//evil.com")).isFalse();
        assertThat(StoreWebRules.isImageUrl("/img/stores/Galerias Prima.png")).isTrue();
        assertThat(StoreWebRules.isImageUrl("/img/../server.tsx")).isFalse();
        assertThat(StoreWebRules.isImageUrl("http://inseguro.com/a.jpg")).isFalse();
    }

    @Test
    void descuentoWebRedondeaHaciaArriba() {
        assertThat(StoreWebRules.webPrice(new BigDecimal("375"), new BigDecimal("15"))).isEqualByComparingTo("319");
        assertThat(StoreWebRules.webPrice(new BigDecimal("375"), BigDecimal.ZERO)).isNull();
        assertThat(StoreWebRules.webPrice(new BigDecimal("375"), null)).isNull();
    }
}
