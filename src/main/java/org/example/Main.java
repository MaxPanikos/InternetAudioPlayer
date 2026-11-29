package org.example;

public class Main {
    public static void main(String[] args) {
        //TEST (on my server)
        AudioPlayer audioPlayer = new AudioPlayer("eyJhbGciOiJIUzM4NCJ9.eyJzdWIiOiJzdXNpayIsImlhdCI6MTc5NTk1NDk3MCwiZXhwIjoxNzk2MDQxMzcwfQ.0EVYeUG12nxurX6EmWoB77S2j0c4WlQTDNQgWc1GXzY3HNsGq7LQadQy9yq0nbhE");
        //AudioPlayer audioPlayer = new AudioPlayer();
        audioPlayer.loadTrack("1", "https://localhost:8443/stream?id=6b0b3097d6a7552234aff38a");
        //audioPlayer.loadTrack("1", "https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3");
        audioPlayer.addStatusListener(s -> System.out.println("Status: " + s));
        try {
            audioPlayer.play("1");
            Thread.sleep(10000);
            audioPlayer.seek(30);
            for (float i = 1.0f; i >= 0.4f; i -= 0.01f) {
                audioPlayer.setVolume(i);
                Thread.sleep(50);
            }
            Thread.sleep(10000);
            audioPlayer.pause();
            Thread.sleep(1000);
            audioPlayer.play("1");
            for (float i = 0.0f; i <= 1.0f; i += 0.01f) {
                audioPlayer.setVolume(i);
                Thread.sleep(50);
            }
            audioPlayer.setVolume(1f);
            Thread.sleep(10000);
            audioPlayer.seek(0);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }
}