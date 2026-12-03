package server.websocket;

import com.google.gson.Gson;
import dataaccess.AuthDAO;
import dataaccess.DataAccessException;
import dataaccess.GameDAO;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsMessageContext;
import model.AuthData;
import model.GameData;
import org.eclipse.jetty.websocket.api.Session;
import websocket.commands.MakeMoveCommand;
import websocket.commands.UserGameCommand;
import websocket.messages.ErrorMessage;
import websocket.messages.LoadGameMessage;
import websocket.messages.NotificationMessage;
import chess.ChessGame;
import chess.ChessMove;
import chess.ChessPosition;
import chess.InvalidMoveException;

import java.io.IOException;

public class WebSocketHandler {
    private final ConnectionManager connections = new ConnectionManager();
    private final AuthDAO authDAO;
    private final GameDAO gameDAO;
    private final Gson gson = new Gson();

    public WebSocketHandler(AuthDAO authDAO, GameDAO gameDAO) {
        this.authDAO = authDAO;
        this.gameDAO = gameDAO;
    }

    public void handleConnect(WsConnectContext ctx) {
        ctx.enableAutomaticPings();
    }

    public void handleClose(WsCloseContext ctx) {
        connections.remove(ctx.session);
    }

    public void handleMessage(WsMessageContext ctx) {
        try {
            UserGameCommand command = gson.fromJson(ctx.message(), UserGameCommand.class);
            switch (command.getCommandType()) {
                case CONNECT -> connect(ctx.session, command);
                case MAKE_MOVE -> makeMove(ctx.session, gson.fromJson(ctx.message(), MakeMoveCommand.class));
                case LEAVE -> leave(ctx.session, command);
                case RESIGN -> resign(ctx.session, command);
            }
        } catch (Exception e) {
            sendError(ctx.session, "Error: " + e.getMessage());
        }
    }

    private void connect(Session session, UserGameCommand command) throws IOException, DataAccessException {
        AuthData auth = authDAO.getAuth(command.getAuthToken());
        if (auth == null) {
            sendError(session, "Error: unauthorized");
            return;
        }

        GameData game = gameDAO.getGame(command.getGameID());
        if (game == null) {
            sendError(session, "Error: invalid game ID");
            return;
        }

        connections.add(command.getGameID(), session);
        connections.sendToSession(session, new LoadGameMessage(game.game()));

        String username = auth.username();
        String message;
        if (username.equals(game.whiteUsername())) {
            message = username + " joined the game as white";
        } else if (username.equals(game.blackUsername())) {
            message = username + " joined the game as black";
        } else {
            message = username + " joined the game as an observer";
        }

        connections.broadcast(command.getGameID(), session, new NotificationMessage(message));
    }

    private void makeMove(Session session, MakeMoveCommand command) throws IOException, DataAccessException {
        AuthData auth = authDAO.getAuth(command.getAuthToken());
        if (auth == null) {
            sendError(session, "Error: unauthorized");
            return;
        }

        GameData gameData = gameDAO.getGame(command.getGameID());
        if (gameData == null) {
            sendError(session, "Error: invalid game ID");
            return;
        }

        ChessGame chessGame = gameData.game();
        if (chessGame.isGameOver()) {
            sendError(session, "Error: game is already over");
            return;
        }

        String username = auth.username();
        ChessGame.TeamColor playerColor = getPlayerColor(username, gameData);
        if (playerColor == null) {
            sendError(session, "Error: observers cannot make moves");
            return;
        }

        if (chessGame.getTeamTurn() != playerColor) {
            sendError(session, "Error: it is not your turn");
            return;
        }

        ChessMove move = command.getMove();
        if (move == null) {
            sendError(session, "Error: invalid move");
            return;
        }

        try {
            chessGame.makeMove(move);
        } catch (InvalidMoveException e) {
            sendError(session, "Error: invalid move");
            return;
        }

        ChessGame.TeamColor opponentColor = (playerColor == ChessGame.TeamColor.WHITE)
                ? ChessGame.TeamColor.BLACK
                : ChessGame.TeamColor.WHITE;

        String statusNotification = buildGameStatusNotification(chessGame, gameData, opponentColor);
        if (chessGame.isInCheckmate(opponentColor) || chessGame.isInStalemate(opponentColor)) {
            chessGame.setGameOver(true);
        }

        gameDAO.updateGame(gameData);

        connections.broadcast(command.getGameID(), null, new LoadGameMessage(chessGame));

        String moveText = username + " moved " + formatMove(move);
        connections.broadcast(command.getGameID(), session, new NotificationMessage(moveText));

        if (statusNotification != null) {
            connections.broadcast(command.getGameID(), null, new NotificationMessage(statusNotification));
        }
    }

    private ChessGame.TeamColor getPlayerColor(String username, GameData gameData) {
        if (username.equals(gameData.whiteUsername())) {
            return ChessGame.TeamColor.WHITE;
        }
        if (username.equals(gameData.blackUsername())) {
            return ChessGame.TeamColor.BLACK;
        }
        return null;
    }

    private String buildGameStatusNotification(ChessGame chessGame, GameData gameData, ChessGame.TeamColor opponentColor) {
        String opponentName = (opponentColor == ChessGame.TeamColor.WHITE)
                ? gameData.whiteUsername()
                : gameData.blackUsername();
        if (opponentName == null) {
            opponentName = opponentColor.toString();
        }

        if (chessGame.isInCheckmate(opponentColor)) {
            return opponentName + " is in checkmate";
        }
        if (chessGame.isInStalemate(opponentColor)) {
            return opponentName + " is in stalemate";
        }
        if (chessGame.isInCheck(opponentColor)) {
            return opponentName + " is in check";
        }
        return null;
    }

    private String formatMove(ChessMove move) {
        String result = formatPosition(move.getStartPosition()) + " to " + formatPosition(move.getEndPosition());
        if (move.getPromotionPiece() != null) {
            result += " (promoted to " + move.getPromotionPiece() + ")";
        }
        return result;
    }

    private String formatPosition(ChessPosition pos) {
        char col = (char) ('a' + pos.getColumn() - 1);
        return "" + col + pos.getRow();
    }

    private void leave(Session session, UserGameCommand command) throws IOException, DataAccessException {
        AuthData auth = authDAO.getAuth(command.getAuthToken());
        if (auth == null) {
            sendError(session, "Error: unauthorized");
            return;
        }

        GameData game = gameDAO.getGame(command.getGameID());
        if (game == null) {
            sendError(session, "Error: invalid game ID");
            return;
        }

        String username = auth.username();
        if (username.equals(game.whiteUsername())) {
            gameDAO.updateGame(new GameData(game.gameID(), null, game.blackUsername(), game.gameName(), game.game()));
        } else if (username.equals(game.blackUsername())) {
            gameDAO.updateGame(new GameData(game.gameID(), game.whiteUsername(), null, game.gameName(), game.game()));
        }

        connections.remove(command.getGameID(), session);
        connections.broadcast(command.getGameID(), session, new NotificationMessage(username + " left the game"));

        if (session.isOpen()) {
            session.close();
        }
    }

    private void resign(Session session, UserGameCommand command) throws IOException, DataAccessException {
        AuthData auth = authDAO.getAuth(command.getAuthToken());
        if (auth == null) {
            sendError(session, "Error: unauthorized");
            return;
        }

        GameData game = gameDAO.getGame(command.getGameID());
        if (game == null) {
            sendError(session, "Error: invalid game ID");
            return;
        }

        String username = auth.username();
        boolean isPlayer = username.equals(game.whiteUsername()) || username.equals(game.blackUsername());
        if (!isPlayer) {
            sendError(session, "Error: observers cannot resign");
            return;
        }

        if (game.game().isGameOver()) {
            sendError(session, "Error: game is already over");
            return;
        }

        game.game().setGameOver(true);
        gameDAO.updateGame(game);

        connections.broadcast(command.getGameID(), null, new NotificationMessage(username + " resigned the game"));
    }

    private void sendError(Session session, String errorMessage) {
        try {
            connections.sendToSession(session, new ErrorMessage(errorMessage));
        } catch (IOException ignored) {
        }
    }
}