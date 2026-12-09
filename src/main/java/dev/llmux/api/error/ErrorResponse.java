package dev.llmux.api.error;

public record ErrorResponse(ErrorBody error) {
    public record ErrorBody(String message, String type, String code) {}

    public static ErrorResponse of(String type, String message){
        return new ErrorResponse(new ErrorBody(message, type, type));
    }
}
