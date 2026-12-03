package client;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import chess.ChessGame;
import chess.ChessMove;
import chess.ChessPiece;
import chess.ChessPosition;
import client.websocket.ServerMessageObserver;
import client.websocket.WebSocketFacade;
import model.RegisterRequest;
import model.LoginRequest;
import model.CreateGameRequest;
import model.JoinGameRequest;
import model.GameData;
import ui.BoardPrinter;
import websocket.messages.ErrorMessage;
import websocket.messages.LoadGameMessage;
import websocket.messages.NotificationMessage;
import websocket.messages.ServerMessage;

public class ChessClient implements ServerMessageObserver {
    private final ServerFacade server;
    private final String serverUrl;
    private String authToken = null;
    private GameData[] savedGames = new GameData[0];

    private WebSocketFacade ws = null;
    private Integer currentGameID = null;
    private ChessGame currentGame = null;
    private boolean isWhitePerspective = true;
    private boolean isObserver = false;
    private boolean confirmingResign = false;

    //The facade connects the server to the brain. The facade starts up here
    public ChessClient(int serverPort) {
        server = new ServerFacade(serverPort);
        serverUrl = "http://localhost:" + serverPort;
    }

    public boolean isLoggedIn() {
        return authToken != null;
    }

    public boolean isInGame() {
        return currentGameID != null;
    }

    //Gets the string and separates it into its distinct parts. # of parameters are stored for future command checks
    public String eval(String input) {
        try {
            var tokens = input.toLowerCase().split(" ");
            var cmd = (tokens.length > 0) ? tokens[0] : "help";
            var params = Arrays.copyOfRange(tokens, 1, tokens.length);

            if (!isLoggedIn()) {
                return evalPreLogin(cmd, params);
            } else if (isInGame()) {
                return evalInGame(cmd, params);
            } else {
                return evalPostLogin(cmd, params);
            }
        } catch (Exception exception) {
            return exception.getMessage();
        }
    }

    //In Pre-Login state, reads the first command and uses case-switch to determine next step. Defaults back to help
    private String evalPreLogin(String cmd, String[] params) throws ResponseException {
        return switch (cmd) {
            case "register" -> register(params);
            case "login" -> login(params);
            case "quit" -> "quit";
            default -> helpPreLogin();
        };
    }

    //Same as above but for Post-Login state
    private String evalPostLogin(String cmd, String[] params) throws Exception {
        return switch (cmd) {
            case "create" -> createGame(params);
            case "list" -> listGames();
            case "join" -> joinGame(params);
            case "observe" -> observeGame(params);
            case "logout" -> logout();
            default -> helpPostLogin();
        };
    }

    //Pre-Login

    //Register command combines inputs into server's register method's expected argument and runs server.register()
    private String register(String[] params) throws ResponseException {
        if (params.length == 3) {
            var request = new RegisterRequest(params[0], params[1], params[2]);
            var result = server.register(request);
            authToken = result.authToken();

            //Refreshes saved games so newly registered players can immediately access saved games w/o running list
            var listResult = server.listGames(authToken);
            savedGames = listResult.games().toArray(new GameData[0]);

            return String.format("Successfully registered and logged in as %s.", result.username());
        }
        return "Expected syntax: register <username> <password> <email>";
    }

    //Login command combines inputs into server's login method's expected argument and runs server.login()
    private String login(String[] params) throws ResponseException {
        if (params.length == 2) {
            var request = new LoginRequest(params[0], params[1]);
            var result = server.login(request);
            authToken = result.authToken();

            //Refreshes saved games so newly logged in players can immediately access saved games w/o running list
            var listResult = server.listGames(authToken);
            savedGames = listResult.games().toArray(new GameData[0]);

            return String.format("Successfully logged in as %s.", result.username());
        }
        return "Expected syntax: login <username> <password>";
    }

    //Outputs the help menu. Meant to be simple enough for a grandma
    private String helpPreLogin() {
        return """
                Available Commands:
                - register <username> <password> <email> - Create an account
                - login <username> <password> - Login to play and observe Chess
                - quit - Exit CL Chess
                - help - List available commands
                """;
    }

    //Post-Login

    //Same as Pre-login, take createGame command and format arguments to fit server.createGame()
    private String createGame(String[] params) throws ResponseException {
        if (params.length == 1) {
            var request = new CreateGameRequest(params[0]);
            server.createGame(request, authToken);

            var listResult = server.listGames(authToken);
            savedGames = listResult.games().toArray(new GameData[0]);

            return String.format("Game '%s' created successfully!", params[0]);
        }
        return "Expected Syntax: create <NAME>";
    }

    //Lists games in database
    private String listGames() throws ResponseException {
        var result = server.listGames(authToken);

        savedGames = result.games().toArray(new GameData[0]);

        StringBuilder sb = new StringBuilder();
        sb.append("Available Games:\n");
        //Lists which players are available
        for (int i = 0; i < savedGames.length; i++) {
            GameData game = savedGames[i];
            String white = game.whiteUsername() != null ? game.whiteUsername() : "Empty";
            String black = game.blackUsername() != null ? game.blackUsername() : "Empty";

            sb.append(String.format("  %d. %S (White: %s, Black: %s)\n",
                    i + 1, game.gameName(), white, black));
        }
        return sb.toString();
    }

    //Connects a user to a game and outputs board. Takes color argument for JoinGameRequest() arguments
    private String joinGame(String[] params) throws Exception {
        if (params.length == 2) {
            try {
                int index = Integer.parseInt(params[0]) - 1;
                if (index < 0 || index >= savedGames.length) {
                    return "Error: Invalid game ID. Run 'list' to see/refresh available games.";
                }

                int gameID = savedGames[index].gameID();
                String color = params[1].toUpperCase();

                var request = new JoinGameRequest(color, gameID);
                server.joinGame(request, authToken);

                currentGameID = gameID;
                isWhitePerspective = !color.equals("BLACK");
                isObserver = false;

                ws = new WebSocketFacade(serverUrl, this);
                ws.connect(authToken, gameID);

                return String.format("Successfully joined game %d as %s.", (index + 1), color);
            } catch (NumberFormatException ex) {
                return "Expected a number for the game ID.";
            }
        }
        return "Expected syntax: join <ID> [WHITE]/[BLACK]";
    }

    //Games are listed and the board of a saved game is output so the user can observe but not modify the board.
    private String observeGame(String[] params) throws Exception {
        if (params.length == 1) {
            try {
                int index = Integer.parseInt(params[0]) - 1;
                if (index < 0 || index >= savedGames.length) {
                    return "Error: Invalid game ID. Run 'list' to see/refresh available games.";
                }

                int gameID = savedGames[index].gameID();

                currentGameID = gameID;
                isWhitePerspective = true;
                isObserver = true;

                ws = new WebSocketFacade(serverUrl, this);
                ws.connect(authToken, gameID);

                return String.format("Now observing game %d. ", (index + 1));
            } catch (NumberFormatException e) {
                return "Expected a number for the game ID.";
            }
        }
        return "Expected: observe <ID>";
    }

    //Logs out user
    private String logout() throws ResponseException {
        server.logout(authToken);
        authToken = null;
        savedGames = new GameData[0];
        return "Logged out successfully.";
    }

    //Outputs the help menu for looged-in user. Grandma should understand, grandpa might have a harder time
    private String helpPostLogin() {
        return """
               Available Commands:
               - create <NAME> - Create a game
               - list - Lists available games
               - join <ID> [WHITE]/[BLACK] - Join a game as White or Black
               - observe <ID> - Observe a game
               - logout - Log out of CL Chess
               - quit - Exit CL Chess
               - help - List available commands
               """;
    }

    private String evalInGame(String cmd, String[] params) throws Exception {
        if (confirmingResign) {
            confirmingResign = false;
            if (cmd.equals("yes") || cmd.equals("y")) {
                ws.resign(authToken, currentGameID);
                return "";
            }
            return "Resign cancelled.";
        }

        return switch (cmd) {
            case "redraw" -> redraw();
            case "move" -> makeMove(params);
            case "highlight" -> highlightMoves(params);
            case "leave" -> leaveGame();
            case "resign" -> resignGame();
            default -> helpInGame();
        };
    }

    private String redraw() {
        if (currentGame == null) {
            return "No board loaded yet.";
        }
        BoardPrinter.printBoard(currentGame.getBoard(), isWhitePerspective);
        return "";
    }

    private String leaveGame() throws Exception {
        if (ws != null && currentGameID != null) {
            ws.leave(authToken, currentGameID);
        }
        ws = null;
        currentGameID = null;
        currentGame = null;
        isObserver = false;
        isWhitePerspective = true;
        confirmingResign = false;
        return "Left the game.";
    }

    private String resignGame() {
        if (isObserver) {
            return "Error: Cannot Resign (Observer)";
        }
        confirmingResign = true;
        return "Are you sure you want to resign? (yes/no)";
    }

    private String makeMove(String[] params) throws Exception {
        if (isObserver) {
            return "Error: Observers cannot make moves.";
        }
        if (params.length < 2 || params.length > 3) {
            return "Expected syntax: move <start> <end> [promotion]";
        }

        ChessPosition start = parsePosition(params[0]);
        ChessPosition end = parsePosition(params[1]);
        if (start == null || end == null) {
            return "Error: Invalid square";
        }

        ChessPiece.PieceType promotion = null;
        if (params.length == 3) {
            promotion = parsePromotion(params[2]);
            if (promotion == null) {
                return "Invalid promotion piece. Use queen/q, rook/r, bishop/b, or knight/k.";
            }
        }

        ChessMove move = new ChessMove(start, end, promotion);
        ws.makeMove(authToken, currentGameID, move);
        return "";
    }

    private String highlightMoves(String[] params) {
        if (currentGame == null) {
            return "No board selected yet.";
        }
        if (params.length != 1) {
            return "Expected syntax: highlight <square>";
        }

        ChessPosition pos = parsePosition(params[0]);
        if (pos == null) {
            return "Error: Invalid square. Use columns a-h and rows 1-8";
        }

        if (currentGame.getBoard().getPiece(pos) == null) {
            return "Error: There is no piece at " + params[0] + ".";
        }

        Collection<ChessMove> validMoves = currentGame.validMoves(pos);
        Set<ChessPosition> destinations = new HashSet<>();
        if (validMoves != null) {
            for (ChessMove move : validMoves) {
                destinations.add(move.getEndPosition());
            }
        }

        BoardPrinter.printBoard(currentGame.getBoard(), isWhitePerspective, pos, destinations);
        return "";
    }

    private ChessPosition parsePosition(String coord) {
        if (coord == null || coord.length() != 2) {
            return null;
        }
        int col = coord.charAt(0) - 'a' + 1;
        int row = coord.charAt(1) - '0';
        if (col < 1 || col > 8 || row < 1 || row > 8) {
            return null;
        }
        return new ChessPosition(row, col);
    }

    private ChessPiece.PieceType parsePromotion(String piece) {
        return switch (piece.toLowerCase()) {
            case "queen", "q" -> ChessPiece.PieceType.QUEEN;
            case "rook", "r" -> ChessPiece.PieceType.ROOK;
            case "bishop", "b" -> ChessPiece.PieceType.BISHOP;
            case "knight", "n" -> ChessPiece.PieceType.KNIGHT;
            default -> null;
        };
    }

    private String helpInGame() {
        return """
                Available Commands:
                - redraw - Redraw the chess board
                - move <start> <end> [promotion]
                - highlight <square> - Highlight legal moves for a piece at that square
                - leave - Leave the current game
                - resign - Forfeit the current game
                - help - List available commands
                """;
    }

    @Override
    public void notify(ServerMessage message) {
        System.out.println();
        switch (message.getServerMessageType()) {
            case LOAD_GAME -> {
                LoadGameMessage loadMsg = (LoadGameMessage) message;
                currentGame = loadMsg.getGame();
                BoardPrinter.printBoard(currentGame.getBoard(), isWhitePerspective);
            }
            case NOTIFICATION -> {
                NotificationMessage notif = (NotificationMessage) message;
                System.out.println(notif.getMessage());
            }
            case ERROR -> {
                ErrorMessage error = (ErrorMessage) message;
                System.out.println(error.getErrorMessage());
            }
        }
        System.out.print("[IN_GAME] >>> ");
    }
}
